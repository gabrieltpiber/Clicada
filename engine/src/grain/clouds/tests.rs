use std::convert::Infallible;
use std::time::Instant;

use super::*;
use crate::grain::{CLEAR, COARSEST, HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, SUPER16_COARSENESS};
use crate::stock::N500T;

const SEED: u64 = 0xfeed_beef_0123_4567;

/// Develops `area` from a latent that holds no more than it has to.
fn develop(
    clouds: &Clouds,
    code: impl Fn(usize, u32, u32) -> u16,
    area: Region,
    threads: usize,
) -> [Vec<u32>; 3] {
    let (reach, frame) = (clouds.reach(), clouds.frame());
    let (x, y) = (area.x.saturating_sub(reach), area.y.saturating_sub(reach));
    let window = Region {
        x,
        y,
        width: (area.x + area.width + reach).min(frame.width) - x,
        height: (area.y + area.height + reach).min(frame.height) - y,
    };
    let codes = [0, 1, 2].map(|layer| -> Vec<u16> {
        let rows = y..y + window.height;
        rows.flat_map(|y| (x..x + window.width).map(move |x| (x, y)))
            .map(|(x, y)| code(layer, x, y))
            .collect()
    });
    let latents = codes.each_ref().map(|codes| Latent::new(window, codes, window.width as usize));
    let mut sums = [(); 3].map(|()| vec![u32::MAX; area.pixels()]);
    let mut developer = CloudDeveloper::new(clouds, area.width, area.height, threads).unwrap();
    developer
        .develop_layers(latents, area, sums.each_mut().map(Vec::as_mut_slice), || {
            Ok::<_, Infallible>(())
        })
        .unwrap();
    sums
}

/// Exposures that change from pixel to pixel over the whole range.
fn uneven(layer: usize, x: u32, y: u32) -> u16 {
    (super::super::philox::draw([x, y, layer as u32, 0], [5, 6])[0] >> 16) as u16
}

fn code(stops: f64) -> u16 {
    ((stops + 16.0) * 2048.0) as u16
}

fn crop(whole: &[u32], from: Region, area: Region) -> Vec<u32> {
    let rows = whole.chunks(from.width as usize).skip((area.y - from.y) as usize);
    rows.take(area.height as usize)
        .flat_map(|row| &row[(area.x - from.x) as usize..][..area.width as usize])
        .copied()
        .collect()
}

#[test]
fn any_part_has_the_grain_of_the_whole() {
    for (by, width, height) in [
        (1.0, 4064, 3044),
        (SUPER16_COARSENESS, 4064, 300),
        (SUPER16_COARSENESS, 90, 8000),
        (COARSEST, 4064, 300),
        (COARSEST, 90, 8192),
        (HALF_FRAME_COARSENESS, 1500, 2000),
        (MEDIUM_COARSENESS, 1530, 1530),
        (1.0, 1000, 40),
    ] {
        let clouds = Clouds::new(&N500T, by, SEED, width, height).unwrap();
        let whole = Region {
            x: 0,
            y: height.saturating_sub(100),
            width: width.min(130),
            height: height.min(100),
        };
        let all = develop(&clouds, uneven, whole, 4);
        for area in [
            Region { x: 0, y: whole.y, width: 7, height: 9 },
            Region { x: 41, y: whole.y + 3, width: 49, height: 31 },
            Region { x: whole.width - 1, y: height - 1, width: 1, height: 1 },
        ] {
            let part = develop(&clouds, uneven, area, 1);
            for (part, all) in part.iter().zip(&all) {
                assert!(*part == crop(all, whole, area), "{area:?} of {width}x{height} at {by}");
            }
        }
    }
}

/// Memory that a thread asks for on its way can't be refused, and ends the app if there is none.
#[test]
fn has_all_its_memory_from_the_start() {
    let every_count = (1..=32).map(|samples| (36.0 / f64::from(samples), 1000));
    let formats = [1.0, HALF_FRAME_COARSENESS, MEDIUM_COARSENESS, SUPER16_COARSENESS, COARSEST];
    let sizes = formats.into_iter().flat_map(|by| [1000, 4080, 8192].map(|side| (by, side)));
    let mut seen = [false; 33];
    for (by, side) in every_count.chain(sizes) {
        let clouds = Clouds::new(&N500T, by, SEED, side, side).unwrap();
        seen[clouds.samples() as usize] = true;
        let light = vec![code(-2.0); (side * (200 + 2 * clouds.reach())) as usize];
        // Of one pixel, narrow, wide, and larger than a square in both directions.
        let square = 192 / clouds.samples();
        for (width, height) in [(1, 1), (1, 60), (250, 1), (square + 9, square + 5)] {
            let mut developer = CloudDeveloper::new(&clouds, width, height, 1).unwrap();
            let room = developer.workers[0].room();
            // In a corner, and then wherever a coarse cell can begin. The last one leaves room.
            let last = [side - width, side - height];
            for (at, less) in [([0, 0], 0), (last, 0), ([1, 301], 0), ([2, 302], 1)] {
                let area = Region {
                    x: at[0].min(last[0]),
                    y: at[1].min(last[1]),
                    width: (width - less).max(1),
                    height: (height - less).max(1),
                };
                let y = area.y.saturating_sub(clouds.reach());
                let bottom = (area.y + area.height + clouds.reach()).min(side);
                let window = Region { x: 0, y, width: side, height: bottom - y };
                let latent = Latent::new(window, &light[..window.pixels()], side as usize);
                let mut sums = [(); 3].map(|()| vec![0; area.pixels()]);
                let sums = sums.each_mut().map(Vec::as_mut_slice);
                let developed =
                    developer.develop_layers([latent; 3], area, sums, || Ok::<_, Infallible>(()));
                developed.unwrap();
                let samples = clouds.samples();
                assert_eq!(developer.workers[0].room(), room, "{area:?}, {samples} samples");
            }
        }
    }
    assert!(seen[1..].iter().all(|seen| *seen), "{seen:?}");
}

#[test]
#[should_panic(expected = "no room for")]
fn takes_no_area_of_another_shape() {
    let clouds = Clouds::new(&N500T, 1.0, SEED, 1000, 1000).unwrap();
    let light = vec![0; 1_000_000];
    let latent = Latent::new(clouds.frame(), &light, 1000);
    let area = Region { x: 0, y: 0, width: 40, height: 10 };
    let mut sums = [(); 3].map(|()| vec![0; area.pixels()]);
    let mut developer = CloudDeveloper::new(&clouds, 20, 60, 1).unwrap();
    let sums = sums.each_mut().map(Vec::as_mut_slice);
    let _ = developer.develop_layers([latent; 3], area, sums, || Ok::<_, Infallible>(()));
}

/// The shader has to name each word as the code does that writes it. Nothing here runs it.
#[test]
fn the_shader_has_the_same_constants() {
    use super::tables::*;
    macro_rules! named {
        ($($name:ident)*) => { vec![$((stringify!($name), $name as u32)),*] };
    }
    let mut expected = named![
        COARSE DEEPEST WHOLE BUCKETS
        AT_SHIFT AT_FACTOR AT_STRAY SHAPE_WORDS AT_COUNTS AT_DYE
        AT_HIGH AT_LOW AT_APERTURE AT_STRAY_WEIGHTS AT_WEIGHTS WEIGHT_WORDS HEAD_WORDS HEADER_WORDS SIDE
        AT_KEY AT_HELD AT_STRIDE AT_PAD AT_ORIGIN AT_AREA AT_CODES AT_LIGHT MOST_TILE
    ];
    let constants = gpu::SHADER.lines().filter_map(|line| line.strip_prefix("const uint "));
    let mut found: Vec<_> = constants
        .filter_map(|line| {
            let (name, value) = line.split_once(" = ").unwrap();
            let value = value.split_once(';').unwrap().0;
            let value = match value.strip_prefix("0x") {
                Some(digits) => u32::from_str_radix(digits.trim_end_matches('u'), 16),
                None => value.trim_end_matches('u').parse(),
            };
            // The shader works some out for itself.
            Some((name, value.ok()?))
        })
        .collect();
    expected.sort();
    found.sort();
    assert_eq!(found, expected);
    // Every tap of the widest blur has a line of its own.
    assert!(gpu::SHADER.contains(&format!("weights_at, {MOST_REACH}u)")));
    // OpenGL ES promises no more memory for a workgroup.
    const { assert!(4 * 2 * SIDE * SIDE <= 16384) };
}

/// One that is missing here would keep a default that fits no format, or stop the shader from compiling.
#[test]
fn the_shader_can_be_set_by_these_numbers_and_no_others() {
    let mut found = Vec::new();
    for line in gpu::SHADER.lines() {
        let Some((layout, declared)) =
            line.strip_prefix("layout(").and_then(|it| it.split_once(')'))
        else {
            continue;
        };
        for (key, id) in layout.split(',').filter_map(|it| it.split_once('=')) {
            let name = match key.trim() {
                "constant_id" => {
                    declared.strip_prefix(" const uint ").unwrap().split(' ').next().unwrap()
                }
                // The size of a workgroup is set by one too.
                key if key.ends_with("_id") => key,
                _ => continue,
            };
            found.push((id.trim().parse().unwrap(), name));
        }
    }
    // None is written in a way that this doesn't see.
    assert_eq!(found.len(), gpu::SHADER.matches("_id =").count());
    found.sort();
    let constants = (1..).zip(gpu::CONSTANTS);
    let expected: Vec<(u32, _)> = [(0, "local_size_x_id")].into_iter().chain(constants).collect();
    assert_eq!(found, expected);
}

/// Whatever a program was compiled for has to fit the tables that it reads.
#[test]
fn programs_are_for_the_grids_of_the_tables() {
    use super::tables::*;
    for by in [1.0, MEDIUM_COARSENESS, HALF_FRAME_COARSENESS, SUPER16_COARSENESS, COARSEST] {
        let clouds = Clouds::new(&N500T, by, SEED, 4064, 3044).unwrap();
        let words = clouds.tables();
        for (at, program) in clouds.programs().into_iter().enumerate() {
            let [samples, shapes_at, shapes, blurs @ ..] = program.constants;
            let (reaches, kinds) = blurs.split_at(6);
            let margin: u32 = reaches.iter().sum();
            assert_eq!(samples, clouds.samples());
            let layer = AT_LAYERS + at % 3 * LAYER_WORDS;
            let (count, expected) = match program.pass {
                gpu::Pass::Coarse => (AT_COARSE_SHAPES, words[layer + AT_COARSE_MARGIN]),
                gpu::Pass::Fine => (AT_FINE_SHAPES, words[layer + AT_FINE_MARGIN]),
                gpu::Pass::Scan => {
                    assert_eq!((at, margin), (6, clouds.tables.scan_reach));
                    continue;
                }
            };
            assert_eq!((shapes, margin), (words[layer + count], expected), "{program:?} at {by}");
            // The shader reads a record as one vector.
            assert_eq!(shapes_at as usize % SHAPE_WORDS, 0);
            let records = words[shapes_at as usize..].chunks(SHAPE_WORDS);
            for (shape, record) in records.take(shapes as usize).enumerate() {
                assert_eq!([record[AT_REACH], record[AT_KIND]], [reaches[shape], kinds[shape]]);
            }
        }
        // Another photo of about that size finds them compiled.
        let larger = Clouds::new(&N500T, by, SEED + 1, 4080, 3060).unwrap();
        assert_eq!(larger.programs(), clouds.programs());
    }
}

#[test]
fn another_seed_moves_the_grain() {
    let area = Region { x: 100, y: 100, width: 40, height: 40 };
    let [one, other] = [1, 1 << 40].map(|seed| {
        let clouds = Clouds::new(&N500T, 1.0, seed, 4000, 3000).unwrap();
        develop(&clouds, |_, _, _| code(0.0), area, 2)
    });
    for (one, other) in one.iter().zip(&other) {
        let same = one.iter().zip(other).filter(|(a, b)| a == b).count();
        assert!(same < 20, "{same} pixels stayed");
    }
    assert!(one[0] != one[1] && one[1] != one[2], "layers share their grain");
}

#[test]
fn stops_when_called_off() {
    let clouds = Clouds::new(&N500T, 1.0, SEED, 4000, 3000).unwrap();
    let area = Region { x: 0, y: 0, width: 128, height: 128 };
    let codes = vec![code(0.0); 4000 * 200];
    let held = Region { x: 0, y: 0, width: 4000, height: 200 };
    let latents = [(); 3].map(|()| Latent::new(held, &codes, 4000));
    let mut developer = CloudDeveloper::new(&clouds, 128, 128, 3).unwrap();
    for last in 1..6 {
        let mut sums = [(); 3].map(|()| vec![0; area.pixels()]);
        let mut checks = 0;
        let stopped =
            developer.develop_layers(latents, area, sums.each_mut().map(|it| &mut it[..]), || {
                checks += 1;
                if checks == last { Err("called off") } else { Ok(()) }
            });
        assert_eq!((stopped, checks), (Err("called off"), last));
    }
}

/// Mean transmittance and the deviation of density x 1000 through 48 µm of evenly lit film, for each layer.
fn measure(clouds: &Clouds, by: f64, stops: f64, area: Region) -> [[f64; 2]; 3] {
    let pixel = 36_000.0 / f64::from(clouds.frame().width.max(clouds.frame().height)) / by;
    let sums = develop(clouds, |_, _, _| code(stops), area, 8);
    // Offsets of the pixels whose centre lies in the aperture.
    let radius = 24.0 / pixel;
    let reach = radius as i32 + 1;
    let inside: Vec<_> = (-reach..=reach)
        .flat_map(|y| (-reach..=reach).map(move |x| (x, y)))
        .filter(|&(x, y)| f64::from(x * x + y * y) <= radius * radius)
        .collect();
    let (width, height) = (area.width as i32, area.height as i32);
    sums.map(|sums| {
        let mut densities = Vec::new();
        for y in (reach..height - reach).step_by((reach as usize / 2).max(1)) {
            for x in (reach..width - reach).step_by((reach as usize / 2).max(1)) {
                let light: f64 = inside
                    .iter()
                    .map(|(dx, dy)| f64::from(sums[((y + dy) * width + x + dx) as usize]))
                    .sum();
                densities.push(-(light / inside.len() as f64 / f64::from(CLEAR)).log10());
            }
        }
        let count = densities.len() as f64;
        let mean = densities.iter().sum::<f64>() / count;
        let variance = densities.iter().map(|it| (it - mean).powi(2)).sum::<f64>() / count;
        // The aperture as whole pixels has another area than the round one.
        let area = inside.len() as f64 * pixel * pixel / (std::f64::consts::PI * 24.0 * 24.0);
        let light = sums.iter().map(|&it| f64::from(it)).sum::<f64>() / sums.len() as f64;
        [light / f64::from(CLEAR), 1000.0 * (variance * area).sqrt()]
    })
}

/// Of Kodak's chart, see `tests/stock/chart.rs`: stops from grey, then the granularity of each layer.
const CHART: [(f64, [f64; 3]); 7] = [
    (-6.21, [5.50, 7.49, 27.70]),
    (-3.72, [8.88, 12.67, 30.87]),
    (-2.06, [9.00, 11.00, 28.57]),
    (-0.40, [6.90, 8.88, 20.49]),
    (0.43, [6.29, 7.59, 19.26]),
    (2.92, [6.40, 8.09, 20.17]),
    (6.24, [5.40, 6.99, 14.80]),
];

/// The scanner is part of what this measures, so the grain comes out a little below the film's own. Run with
/// `--nocapture` for the numbers.
#[test]
fn has_the_tone_of_the_stock_and_the_granularity_of_the_chart() {
    let area = Region { x: 300, y: 300, width: 500, height: 500 };
    let mut misses = Vec::new();
    for by in [1.0, SUPER16_COARSENESS, COARSEST] {
        let clouds = Clouds::new(&N500T, by, SEED, 4064, 3044).unwrap();
        for (stops, chart) in CHART {
            // Where the chart is read off, up to a quarter step of the levels.
            let measured = measure(&clouds, by, stops, area);
            for (layer, ([light, grain], chart)) in measured.into_iter().zip(chart).enumerate() {
                let expected = crate::film::transmittance(&N500T.layers[layer], stops);
                let (tone, grain) = (light / expected - 1.0, grain / chart - 1.0);
                println!("{by:.1} {stops:+.2} {layer}: light {tone:+.4}, grain {grain:+.3}");
                if tone.abs() > 0.006 || !(-0.13..0.09).contains(&grain) {
                    misses.push(format!("{by:.1} {stops:+.2} {layer}: {tone:+.4} {grain:+.3}"));
                }
            }
        }
    }
    assert!(misses.is_empty(), "{misses:#?}");
}

/// Neighbours far enough apart have nothing to do with each other, whatever grid they were drawn on.
#[test]
fn shows_no_pattern() {
    let clouds = Clouds::new(&N500T, 1.0, SEED, 4064, 3044).unwrap();
    let area = Region { x: 500, y: 500, width: 400, height: 400 };
    let sums = develop(&clouds, |_, _, _| code(-1.0), area, 8);
    for (layer, sums) in sums.iter().enumerate() {
        let mean = sums.iter().map(|&it| f64::from(it)).sum::<f64>() / sums.len() as f64;
        let off: Vec<f64> = sums.iter().map(|&it| f64::from(it) - mean).collect();
        let together = |x: usize, y: usize| -> f64 {
            let rows = off.chunks(400).zip(off.chunks(400).skip(y));
            rows.map(|(a, b)| a.iter().zip(&b[x..]).map(|(a, b)| a * b).sum::<f64>()).sum::<f64>()
        };
        let whole = together(0, 0);
        for (x, y) in (0..40).flat_map(|y| (0..40).map(move |x| (x, y))) {
            if x * x + y * y > 15 * 15 {
                let share = together(x, y) / whole;
                assert!(share.abs() < 0.035, "layer {layer} repeats after {x},{y}: {share}");
            }
        }
    }
}

/// How long this takes on the machine at hand. Run it alone with `--ignored --nocapture`.
#[test]
#[ignore = "a measurement"]
fn takes() {
    for by in [1.0, SUPER16_COARSENESS, MEDIUM_COARSENESS] {
        let started = Instant::now();
        let clouds = Clouds::new(&N500T, by, SEED, 4064, 3044).unwrap();
        let set_up = started.elapsed();
        let area = Region { x: 0, y: 0, width: 1024, height: 512 };
        let started = Instant::now();
        develop(&clouds, |_, _, _| code(0.0), area, 4);
        let per_megapixel = started.elapsed().as_secs_f64() / 0.524_288;
        println!(
            "{by:.2}: {set_up:?} to set up, {per_megapixel:.3} s for a megapixel on 4 threads"
        );
    }
}
