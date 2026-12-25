//! Philox4x32-10, the counter-based random generator of Salmon et al. 2011.
//!
//! It keeps no state: a counter and a key always give the same four words, so any crystal can be
//! regenerated without its neighbours. Written from the paper and checked against the authors'
//! published vectors.

const MULTIPLIERS: [u32; 2] = [0xD251_1F53, 0xCD9E_8D57];
const KEY_STEPS: [u32; 2] = [0x9E37_79B9, 0xBB67_AE85];
const ROUNDS: usize = 10;

/// Counters worked on together. Lanes give the compiler independent work to vectorise.
pub const LANES: usize = 16;

/// Four random words for one counter.
#[cfg(test)]
pub fn draw(counter: [u32; 4], key: [u32; 2]) -> [u32; 4] {
    lanes(counter.map(|word| [word]), key).map(|[word]| word)
}

/// Four random words for each of [`LANES`] counters. Word `w` of counter `n` is at `[w][n]`, going
/// in and coming out.
#[inline(never)]
pub fn draw_lanes(counters: &[[u32; LANES]; 4], key: [u32; 2]) -> [[u32; LANES]; 4] {
    lanes(*counters, key)
}

/// The low halves are multiplied separately on purpose. Taking them from the 64-bit products gives
/// the same words, but LLVM 23 then compiles the 16 lanes to scalar code on AArch64, with about
/// eight times the instructions.
#[inline(always)]
fn lanes<const N: usize>(mut words: [[u32; N]; 4], mut key: [u32; 2]) -> [[u32; N]; 4] {
    for _ in 0..ROUNDS {
        for lane in 0..N {
            let (first, second) = (words[0][lane], words[2][lane]);
            words[0][lane] = high(second, MULTIPLIERS[1]) ^ words[1][lane] ^ key[0];
            words[1][lane] = second.wrapping_mul(MULTIPLIERS[1]);
            words[2][lane] = high(first, MULTIPLIERS[0]) ^ words[3][lane] ^ key[1];
            words[3][lane] = first.wrapping_mul(MULTIPLIERS[0]);
        }
        key = [key[0].wrapping_add(KEY_STEPS[0]), key[1].wrapping_add(KEY_STEPS[1])];
    }
    words
}

/// The high half of a 64-bit product.
#[inline(always)]
fn high(a: u32, b: u32) -> u32 {
    ((u64::from(a) * u64::from(b)) >> 32) as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The `philox4x32 10` lines of Random123's `tests/kat_vectors`.
    #[test]
    fn matches_the_published_vectors() {
        assert_eq!(draw([0; 4], [0; 2]), [0x6627e8d5, 0xe169c58d, 0xbc57ac4c, 0x9b00dbd8]);
        assert_eq!(
            draw([u32::MAX; 4], [u32::MAX; 2]),
            [0x408f276d, 0x41c83b0e, 0xa20bc7c6, 0x6d5451fd]
        );
        assert_eq!(
            draw([0x243f6a88, 0x85a308d3, 0x13198a2e, 0x03707344], [0xa4093822, 0x299f31d0]),
            [0xd16cfe09, 0x94fdcceb, 0x5001e420, 0x24126ea1]
        );
    }

    #[test]
    fn lanes_equal_single_draws() {
        let key = [0x1234_5678, 0x9abc_def0];
        let counter = |lane: usize| {
            let lane = lane as u32;
            [7 * lane, u32::MAX - lane, 0x2f5 ^ lane, lane << 20]
        };
        let counters = std::array::from_fn(|word| std::array::from_fn(|lane| counter(lane)[word]));
        let words = draw_lanes(&counters, key);
        for lane in 0..LANES {
            assert_eq!(words.map(|word| word[lane]), draw(counter(lane), key));
        }
    }
}
