//! Is the grain free of patterns, and the same however it is computed? Tests T7 and T8 of
//! `docs/film.md`.

use std::f64::consts::TAU;
use std::panic::{AssertUnwindSafe, catch_unwind};

use clicada_engine::grain::{Developer, Grain, Latent, Layer, Region};
use clicada_engine::stock::N500T;

const LAYERS: [Layer; 3] = [Layer::Red, Layer::Green, Layer::Blue];
const GREY: u16 = 16 * 2048;

fn grain(seed: u64, width: u32, height: u32) -> Grain {
    Grain::new(&N500T, seed, width, height).unwrap()
}

/// Develops a region from its own window, whose pixels get the code that `code` gives for their
/// place in the frame.
fn develop(
    developer: &mut Developer,
    window: Region,
    layer: Layer,
    region: Region,
    code: impl Fn(u32, u32) -> u16,
) -> Vec<u32> {
    let codes = codes(window, code);
    let latent = Latent::new(window, &codes, window.width as usize);
    let mut sums = vec![0; region.pixels()];
    developer.develop(layer, &latent, region, &mut sums, carry_on).unwrap();
    sums
}

fn codes(region: Region, code: impl Fn(u32, u32) -> u16) -> Vec<u16> {
    let rows = region.y..region.y + region.height;
    rows.flat_map(|y| (region.x..region.x + region.width).map(move |x| (x, y)))
        .map(|(x, y)| code(x, y))
        .collect()
}

fn carry_on() -> Result<(), ()> {
    Ok(())
}

/// Codes that differ from pixel to pixel, spread evenly from 0 to `below`.
fn uneven(x: u32, y: u32, below: u32) -> u16 {
    let mixed = (y * 4001 + x).wrapping_mul(2_654_435_769) >> 16;
    ((mixed * below) >> 16) as u16
}

/// Uneven light, up to 4 stops over grey.
fn uneven_light(x: u32, y: u32) -> u16 {
    uneven(x, y, 20 * 2048)
}

/// T7: no spectral peak at cell or tile size.
#[test]
fn has_no_pattern_of_cells_or_blocks() {
    // 1152 pixels hold 324 crystal cells and 18 blocks, so both repeat at multiples of 18 cycles.
    const SIDE: usize = 1152;
    const REPEATS: usize = 18;
    let region = Region { x: 1000, y: 900, width: SIDE as u32, height: SIDE as u32 };
    let grain = grain(7, 4000, 3000);
    let mut developer = Developer::new(&grain, 4).unwrap();
    for layer in LAYERS {
        let window = grain.window(layer, region);
        let sums = develop(&mut developer, window, layer, region, |_, _| GREY);
        // Along one axis, add up the other. Grain averages out and a grid does not.
        let mut profiles = [vec![0.0; SIDE], vec![0.0; SIDE]];
        for (pixel, &sum) in sums.iter().enumerate() {
            profiles[0][pixel % SIDE] += f64::from(sum);
            profiles[1][pixel / SIDE] += f64::from(sum);
        }
        for (axis, profile) in profiles.iter().enumerate() {
            let power: Vec<f64> = (0..SIDE / 2).map(|cycles| power(profile, cycles)).collect();
            for cycles in (REPEATS..SIDE / 2).step_by(REPEATS) {
                let near = cycles.saturating_sub(40).max(1)..(cycles + 41).min(SIDE / 2);
                let near: Vec<f64> = near
                    .filter(|cycles| cycles % REPEATS != 0)
                    .map(|cycles| power[cycles])
                    .collect();
                let usual = near.iter().sum::<f64>() / near.len() as f64;
                // Chance exceeds 16 times the usual power once in nine million frequencies.
                let peak = power[cycles] / usual;
                assert!(peak < 16.0, "{layer:?} axis {axis}: {peak:.1} at {cycles} cycles");
            }
        }
    }
}

/// Power of the wave that repeats `cycles` times over the profile.
fn power(profile: &[f64], cycles: usize) -> f64 {
    let turn = TAU * cycles as f64 / profile.len() as f64;
    let part = |wave: fn(f64) -> f64| -> f64 {
        profile.iter().enumerate().map(|(at, value)| value * wave(turn * at as f64)).sum()
    };
    part(f64::cos).powi(2) + part(f64::sin).powi(2)
}

/// T7: +1 EV never un-develops a crystal, so no pixel gets lighter on the negative.
#[test]
fn more_light_only_adds_dye() {
    let region = Region { x: 300, y: 2000, width: 200, height: 150 };
    let grain = grain(8, 4000, 3000);
    let mut developer = Developer::new(&grain, 4).unwrap();
    for layer in LAYERS {
        let window = grain.window(layer, region);
        let code = |x, y| uneven(x, y, 65_536 - 2048);
        let darker = develop(&mut developer, window, layer, region, code);
        let brighter = develop(&mut developer, window, layer, region, |x, y| code(x, y) + 2048);
        assert!(brighter.iter().zip(&darker).all(|(after, before)| after <= before), "{layer:?}");
        let changed = brighter.iter().zip(&darker).filter(|(after, before)| after < before).count();
        assert!(changed > region.pixels() * 9 / 10, "{layer:?}: only {changed} pixels changed");
    }
}

/// T7: each photo has its own grain, and so does each layer.
#[test]
fn seeds_and_layers_are_unrelated() {
    let region = Region { x: 0, y: 0, width: 256, height: 256 };
    // The second seed differs in its upper half only.
    let [first, second] = [9, 9 + (1 << 32)].map(|seed| {
        let grain = grain(seed, 4000, 3000);
        let mut developer = Developer::new(&grain, 4).unwrap();
        LAYERS.map(|layer| {
            let window = grain.window(layer, region);
            develop(&mut developer, window, layer, region, |_, _| GREY)
        })
    });
    let pairs = [
        ("red of two seeds", &first[0], &second[0]),
        ("green of two seeds", &first[1], &second[1]),
        ("blue of two seeds", &first[2], &second[2]),
        ("red and green", &first[0], &first[1]),
        ("green and blue", &first[1], &first[2]),
        ("blue and red", &first[2], &first[0]),
    ];
    for (name, a, b) in pairs {
        let correlation = correlation(a, b);
        assert!(correlation.abs() < 0.04, "{name}: {correlation:.3}");
    }
}

fn correlation(a: &[u32], b: &[u32]) -> f64 {
    let centred = |sums: &[u32]| -> Vec<f64> {
        let mean = sums.iter().map(|&sum| f64::from(sum)).sum::<f64>() / sums.len() as f64;
        sums.iter().map(|&sum| f64::from(sum) - mean).collect()
    };
    let (a, b) = (centred(a), centred(b));
    let dot = |a: &[f64], b: &[f64]| a.iter().zip(b).map(|(a, b)| a * b).sum::<f64>();
    dot(&a, &b) / (dot(&a, &a) * dot(&b, &b)).sqrt()
}

/// T8: 1, 2 and 8 threads, and a render that was cancelled part way before it ran again with the
/// same working memory.
#[test]
fn threads_and_cancelling_do_not_change_the_grain() {
    // 25 blocks.
    let region = Region { x: 2100, y: 1700, width: 300, height: 290 };
    let grain = grain(10, 4000, 3000);
    for layer in LAYERS {
        let window = grain.window(layer, region);
        let codes = codes(window, uneven_light);
        let latent = Latent::new(window, &codes, window.width as usize);
        let mut expected = vec![0; region.pixels()];
        let mut alone = Developer::new(&grain, 1).unwrap();
        alone.develop(layer, &latent, region, &mut expected, carry_on).unwrap();
        for threads in [1, 2, 8] {
            let mut developer = Developer::new(&grain, threads).unwrap();
            let mut sums = vec![u32::MAX; region.pixels()];
            for allowed in [0, 1] {
                let mut checks = 0;
                let cancelled = developer.develop(layer, &latent, region, &mut sums, || {
                    checks += 1;
                    if checks > allowed { Err("cancelled") } else { Ok(()) }
                });
                assert_eq!((cancelled, checks), (Err("cancelled"), allowed + 1));
                // Helpers finish whatever they took by then, so only a lone thread is predictable.
                match (allowed, threads) {
                    (0, _) => assert_eq!(developed(&sums), 0, "{layer:?} on {threads} threads"),
                    (_, 1) => assert_eq!(developed(&sums), 64 * 64, "{layer:?}"),
                    _ => {}
                }
            }

            developer.develop(layer, &latent, region, &mut sums, carry_on).unwrap();
            assert!(sums == expected, "{layer:?} on {threads} threads");
        }
    }
}

/// T8 for all layers at once: they get the sums that each gets on its own, whatever the threads and
/// however often it was cancelled before. Each has its own light, or two could be swapped unnoticed.
#[test]
fn pooling_the_layers_does_not_change_the_grain() {
    // 25 blocks in each layer.
    const BLOCKS: usize = 25;
    let region = Region { x: 2100, y: 1700, width: 300, height: 290 };
    let grain = grain(12, 4000, 3000);
    let light = |layer: Layer, x: u32, y: u32| uneven_light(x + 100 * layer as u32, y);
    let windows = LAYERS.map(|layer| grain.window(layer, region));
    let expected = {
        let mut alone = Developer::new(&grain, 1).unwrap();
        LAYERS.map(|layer| {
            let window = windows[layer as usize];
            develop(&mut alone, window, layer, region, |x, y| light(layer, x, y))
        })
    };
    let codes = LAYERS.map(|layer| codes(windows[layer as usize], |x, y| light(layer, x, y)));
    let latents = LAYERS.map(|layer| {
        let window = windows[layer as usize];
        Latent::new(window, &codes[layer as usize], window.width as usize)
    });

    for threads in [1, 3, 5, 8] {
        let mut developer = Developer::new(&grain, threads).unwrap();
        let mut sums = [(); 3].map(|()| vec![u32::MAX; region.pixels()]);
        for allowed in [0, 1, BLOCKS + 1] {
            // Only a lone thread is sure to check that often, and to be in the second layer by then.
            if allowed > 1 && threads > 1 {
                continue;
            }
            let mut checks = 0;
            let layers = sums.each_mut().map(Vec::as_mut_slice);
            let cancelled = developer.develop_layers(latents, region, layers, || {
                checks += 1;
                if checks > allowed { Err("cancelled") } else { Ok(()) }
            });
            assert_eq!((cancelled, checks), (Err("cancelled"), allowed + 1));
            let done = sums.each_ref().map(|sums| developed(sums));
            match (allowed, threads) {
                (0, _) => assert_eq!(done, [0; 3], "on {threads} threads"),
                (1, 1) => assert_eq!(done, [64 * 64, 0, 0]),
                (_, 1) => assert_eq!(done, [region.pixels(), 64 * 64, 0]),
                _ => assert!(done[2] < region.pixels(), "{threads} threads went on"),
            }
        }

        let layers = sums.each_mut().map(Vec::as_mut_slice);
        developer.develop_layers(latents, region, layers, carry_on).unwrap();
        for ((layer, sums), expected) in LAYERS.into_iter().zip(&sums).zip(&expected) {
            assert!(sums == expected, "{layer:?} on {threads} threads");
        }
    }
}

fn developed(sums: &[u32]) -> usize {
    sums.iter().filter(|&&sum| sum != u32::MAX).count()
}

/// Helpers must not develop the rest of a region that nobody will use.
#[test]
fn a_panic_stops_every_thread() {
    // 100 blocks, of which two threads finish a few before the second check.
    let region = Region { x: 1000, y: 1000, width: 640, height: 640 };
    let grain = grain(11, 4000, 3000);
    let window = grain.window(Layer::Red, region);
    let codes = codes(window, |_, _| GREY);
    let latent = Latent::new(window, &codes, window.width as usize);
    let mut developer = Developer::new(&grain, 2).unwrap();
    let mut sums = vec![u32::MAX; region.pixels()];
    let mut checks = 0;
    let render = AssertUnwindSafe(|| {
        developer.develop(Layer::Red, &latent, region, &mut sums, || {
            checks += 1;
            assert!(checks < 2, "the check itself failed");
            carry_on()
        })
    });
    assert!(catch_unwind(render).is_err());
    assert!(developed(&sums) < region.pixels(), "the helper went on");

    // What it left behind does not show in the next region.
    let next = Region { x: 1010, y: 1003, width: 70, height: 9 };
    let window = grain.window(Layer::Blue, next);
    let expected = {
        let mut fresh = Developer::new(&grain, 1).unwrap();
        develop(&mut fresh, window, Layer::Blue, next, uneven_light)
    };
    assert!(develop(&mut developer, window, Layer::Blue, next, uneven_light) == expected);
}

/// T8: three tile sizes, last tile first, each a crop that sees only its own window.
///
/// The frame is thin, 36 mm of film by 1.3 mm, and only its two ends are developed. Together they
/// touch all four edges, and each covers 5 x 3 blocks.
#[test]
fn tiles_do_not_change_the_grain() {
    const FRAME: [u32; 2] = [4000, 140];
    let grain = grain(10, FRAME[0], FRAME[1]);
    let mut developer = Developer::new(&grain, 4).unwrap();
    let ends = [0, FRAME[0] - 300].map(|x| Region { x, y: 0, width: 300, height: FRAME[1] });
    for (layer, end) in LAYERS.into_iter().flat_map(|layer| ends.map(|end| (layer, end))) {
        let window = grain.window(layer, end);
        let expected = develop(&mut developer, window, layer, end, uneven_light);
        for (width, height) in [(150, 70), (64, 128), (133, 45)] {
            let mut sums = vec![0; end.pixels()];
            for top in (0..end.height).step_by(height as usize).rev() {
                for left in (0..end.width).step_by(width as usize).rev() {
                    let tile = Region {
                        x: end.x + left,
                        y: end.y + top,
                        width: width.min(end.width - left),
                        height: height.min(end.height - top),
                    };
                    let window = grain.window(layer, tile);
                    let crop = develop(&mut developer, window, layer, tile, uneven_light);
                    let rows = sums[(top * end.width + left) as usize..]
                        .chunks_mut(end.width as usize)
                        .zip(crop.chunks(tile.width as usize));
                    for (row, crop) in rows {
                        row[..crop.len()].copy_from_slice(crop);
                    }
                }
            }
            assert!(sums == expected, "{layer:?} {end:?} in {width} x {height} tiles");
        }
    }
}

/// Mistakes in our own code panic before any work starts, whatever their size.
#[test]
fn misuse_fails_up_front() {
    let panics = |misuse: &mut dyn FnMut()| catch_unwind(AssertUnwindSafe(misuse)).is_err();
    let region = |[x, y, width, height]: [u32; 4]| Region { x, y, width, height };

    for (width, height) in [(0, 0), (0, 3), (3, 0), (8193, 1), (1, u32::MAX)] {
        assert!(panics(&mut || drop(grain(1, width, height))), "a frame of {width} x {height}");
    }
    // The extremes that are allowed.
    for (width, height) in [(1, 1), (8192, 1), (8192, 8192)] {
        Developer::new(&grain(1, width, height), 1).unwrap();
    }

    let grain = grain(1, 400, 300);
    let mut developer = Developer::new(&grain, 2).unwrap();
    assert!(panics(&mut || drop(Developer::new(&grain, 0))), "no threads");

    let good = region([390, 290, 10, 10]);
    let whole = region([0, 0, 400, 300]);
    let codes = vec![0; whole.pixels()];
    let latent = Latent::new(whole, &codes, 400);
    let mut fails = |latent: &Latent, wrong: Region, sums: usize| {
        let mut sums = vec![7; sums];
        let mut started = false;
        let failed = panics(&mut || {
            let check = || {
                started = true;
                carry_on()
            };
            developer.develop(Layer::Red, latent, wrong, &mut sums, check).unwrap();
        });
        failed && !started && sums.iter().all(|&sum| sum == 7)
    };
    let wrong = [
        [5, 5, 0, 5],
        [5, 5, 5, 0],
        [0, 0, 0, 0],
        [391, 290, 10, 10],
        [u32::MAX, 0, 2, 1],
        [0, u32::MAX, 1, u32::MAX],
        [1, 0, u32::MAX, 1],
    ];
    for wrong in wrong.map(region) {
        assert!(
            panics(&mut || {
                grain.window(Layer::Red, wrong);
            }),
            "window of {wrong:?}"
        );
        assert!(fails(&latent, wrong, wrong.pixels().min(100)), "{wrong:?}");
    }
    assert!(fails(&latent, good, 99), "too few sums");
    let bare = Latent::new(good, &codes, 10);
    assert!(fails(&bare, good, 100), "a latent without a border");

    // Nor do the first layers start if only the last is wrong.
    for (blue, blue_sums) in [(bare, 100), (latent, 99)] {
        let mut sums = [100, 100, blue_sums].map(|sums| vec![7; sums]);
        let mut started = false;
        let failed = panics(&mut || {
            let layers = sums.each_mut().map(Vec::as_mut_slice);
            let check = || {
                started = true;
                carry_on()
            };
            developer.develop_layers([latent, latent, blue], good, layers, check).unwrap();
        });
        assert!(failed && !started && sums.iter().flatten().all(|&sum| sum == 7));
    }

    for (wrong, codes, stride) in [
        ([0, 0, 0, 5], 100, 10),
        ([0, 0, 5, 0], 100, 10),
        ([0, 0, 10, 10], 99, 10),
        ([0, 0, 10, 10], 100, 9),
        ([0, 0, 10, 10], 108, 11),
        ([0, 0, 10, u32::MAX], 100, usize::MAX),
        ([0, 0, u32::MAX, u32::MAX], 100, u32::MAX as usize),
    ] {
        let codes = vec![0; codes];
        let wrong = region(wrong);
        assert!(
            panics(&mut || {
                Latent::new(wrong, &codes, stride);
            }),
            "{wrong:?} {stride}"
        );
    }
    // The last row may end with its last code.
    Latent::new(region([0, 0, 10, 10]), &codes[..109], 11);
}
