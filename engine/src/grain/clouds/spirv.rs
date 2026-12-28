//! Gives the specialization constants of a SPIR-V module their values, and works out all that depends on them.
//!
//! Vulkan does that too when it makes a pipeline. But the compiler of an Adreno 740 crashes on the constants of
//! `clouds.comp`, or gets pixels wrong. It has no trouble with plain ones, so that is what this turns them into.

use std::collections::{HashMap, HashSet};

use crate::error::{Error, Result};

/// Words before the first instruction, and the one that they start with.
const HEADER: usize = 5;
const MAGIC: u32 = 0x0723_0203;

/// An instruction starts with how many words it has, in the upper half, and one of these.
mod op {
    pub const TYPE_BOOL: u32 = 20;
    pub const CONSTANT_TRUE: u32 = 41;
    pub const CONSTANT_FALSE: u32 = 42;
    pub const CONSTANT: u32 = 43;
    pub const CONSTANT_COMPOSITE: u32 = 44;
    pub const SPEC_CONSTANT_TRUE: u32 = 48;
    pub const SPEC_CONSTANT_FALSE: u32 = 49;
    pub const SPEC_CONSTANT: u32 = 50;
    pub const SPEC_CONSTANT_COMPOSITE: u32 = 51;
    pub const SPEC_CONSTANT_OP: u32 = 52;
    pub const DECORATE: u32 = 71;
    pub const ADD: u32 = 128;
    pub const SUBTRACT: u32 = 130;
    pub const MULTIPLY: u32 = 132;
    pub const DIVIDE: u32 = 134;
    pub const SELECT: u32 = 169;
    pub const GREATER: u32 = 172;
    pub const GREATER_OR_EQUAL: u32 = 174;
    pub const SHIFT_RIGHT: u32 = 194;
}

/// The decoration that gives a constant the number that it is set by.
const SPEC_ID: u32 = 1;

/// The same `code` with the constant of each number set to the value there. A constant without a number keeps its
/// default, as nobody could set that. Fails if there is no value for a number, if this isn't a whole module, or if
/// a constant depends on others in a way that `clouds.comp` has no use for.
pub fn freeze(code: &[u32], values: &[u32]) -> Result<Vec<u32>> {
    let broken =
        |what: String| Error::Accelerator(format!("a shader can't be specialized: {what}"));
    let (header, mut rest) =
        code.split_at_checked(HEADER).ok_or_else(|| broken("it has no header".into()))?;
    if header[0] != MAGIC {
        return Err(broken("it isn't SPIR-V".into()));
    }
    let mut frozen = Vec::with_capacity(code.len());
    frozen.extend_from_slice(header);
    // By their ids: the numbers of constants, and what all constants of one word came to so far.
    let mut numbers = HashMap::new();
    let mut known = HashMap::new();
    let mut bool_types = HashSet::new();
    while let Some(&first) = rest.first() {
        let (kind, length) = (first & 0xFFFF, (first >> 16) as usize);
        let whole = rest.split_at_checked(length).filter(|_| length > 0);
        let (instruction, after) = whole.ok_or_else(|| broken("it ends too soon".into()))?;
        rest = after;
        let value = match (kind, &instruction[1..]) {
            (op::DECORATE, &[id, SPEC_ID, number]) => {
                numbers.insert(id, number as usize);
                continue;
            }
            (op::TYPE_BOOL, &[id]) => {
                bool_types.insert(id);
                None
            }
            (op::CONSTANT, &[_, id, value]) => {
                known.insert(id, value);
                None
            }
            (op::CONSTANT_TRUE | op::CONSTANT_FALSE, &[_, id]) => {
                known.insert(id, u32::from(kind == op::CONSTANT_TRUE));
                None
            }
            (op::SPEC_CONSTANT_COMPOSITE, parts) => {
                frozen.push((length as u32) << 16 | op::CONSTANT_COMPOSITE);
                frozen.extend_from_slice(parts);
                continue;
            }
            (op::SPEC_CONSTANT, &[of, id, default]) => {
                let value = match numbers.get(&id) {
                    Some(&number) => *values
                        .get(number)
                        .ok_or_else(|| broken(format!("constant {number} has no value")))?,
                    None => default,
                };
                Some((of, id, value))
            }
            (op::SPEC_CONSTANT_OP, &[of, id, kind, ref operands @ ..]) => {
                let operands: Option<Vec<u32>> =
                    operands.iter().map(|operand| known.get(operand).copied()).collect();
                let value = operands.and_then(|operands| work_out(kind, &operands));
                Some((of, id, value.ok_or_else(|| broken(format!("operation {kind}")))?))
            }
            (
                op::SPEC_CONSTANT_TRUE
                | op::SPEC_CONSTANT_FALSE
                | op::SPEC_CONSTANT
                | op::SPEC_CONSTANT_OP,
                _,
            ) => return Err(broken(format!("constant of kind {kind}"))),
            _ => None,
        };
        match value {
            Some((of, id, value)) => {
                known.insert(id, value);
                if bool_types.contains(&of) {
                    let kind = if value == 0 { op::CONSTANT_FALSE } else { op::CONSTANT_TRUE };
                    frozen.extend([3 << 16 | kind, of, id]);
                } else {
                    frozen.extend([4 << 16 | op::CONSTANT, of, id, value]);
                }
            }
            None => frozen.extend_from_slice(instruction),
        }
    }
    Ok(frozen)
}

/// What an operation on unsigned numbers comes to. Something that is true is 1.
fn work_out(kind: u32, operands: &[u32]) -> Option<u32> {
    Some(match (kind, operands) {
        (op::ADD, &[a, b]) => a.wrapping_add(b),
        (op::SUBTRACT, &[a, b]) => a.wrapping_sub(b),
        (op::MULTIPLY, &[a, b]) => a.wrapping_mul(b),
        (op::DIVIDE, &[a, b]) => a.checked_div(b)?,
        (op::SHIFT_RIGHT, &[a, b]) => a.checked_shr(b)?,
        (op::GREATER, &[a, b]) => (a > b).into(),
        (op::GREATER_OR_EQUAL, &[a, b]) => (a >= b).into(),
        (op::SELECT, &[condition, a, b]) => {
            if condition != 0 {
                a
            } else {
                b
            }
        }
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const BOOL: u32 = 90;
    const UINT: u32 = 91;

    fn module(instructions: &[&[u32]]) -> Vec<u32> {
        let mut words = vec![MAGIC, 0x0001_0300, 0, 100, 0];
        for instruction in instructions {
            words.push((instruction.len() as u32) << 16 | instruction[0]);
            words.extend(&instruction[1..]);
        }
        words
    }

    /// The operations by hand: `a` of number 0, `b` of number 2, and what they come to.
    fn sample() -> Vec<u32> {
        module(&[
            &[op::DECORATE, 1, SPEC_ID, 0],
            &[op::DECORATE, 2, SPEC_ID, 2],
            &[op::DECORATE, 40, 6, 4],
            &[op::TYPE_BOOL, BOOL],
            &[21, UINT, 32, 0],
            &[op::CONSTANT, UINT, 3, 2],
            &[op::SPEC_CONSTANT, UINT, 1, 7],
            &[op::SPEC_CONSTANT, UINT, 2, 5],
            &[op::SPEC_CONSTANT_OP, UINT, 10, op::ADD, 1, 2],
            &[op::SPEC_CONSTANT_OP, UINT, 11, op::SUBTRACT, 10, 3],
            &[op::SPEC_CONSTANT_OP, UINT, 12, op::MULTIPLY, 11, 2],
            &[op::SPEC_CONSTANT_OP, UINT, 13, op::DIVIDE, 12, 3],
            &[op::SPEC_CONSTANT_OP, UINT, 14, op::SHIFT_RIGHT, 13, 3],
            &[op::SPEC_CONSTANT_OP, BOOL, 15, op::GREATER, 1, 2],
            &[op::SPEC_CONSTANT_OP, BOOL, 16, op::GREATER_OR_EQUAL, 2, 2],
            &[op::SPEC_CONSTANT_OP, UINT, 17, op::SELECT, 15, 10, 3],
            &[op::SPEC_CONSTANT_COMPOSITE, 92, 18, 1, 17, 3],
            &[61, 1, 2, 3],
        ])
    }

    /// What [`sample`] has to become: `a` and `b`, the numbers in order, then the two conditions.
    fn expected([a, b]: [u32; 2], sums: [u32; 5], conditions: [u32; 2], chosen: u32) -> Vec<u32> {
        module(&[
            &[op::DECORATE, 40, 6, 4],
            &[op::TYPE_BOOL, BOOL],
            &[21, UINT, 32, 0],
            &[op::CONSTANT, UINT, 3, 2],
            &[op::CONSTANT, UINT, 1, a],
            &[op::CONSTANT, UINT, 2, b],
            &[op::CONSTANT, UINT, 10, sums[0]],
            &[op::CONSTANT, UINT, 11, sums[1]],
            &[op::CONSTANT, UINT, 12, sums[2]],
            &[op::CONSTANT, UINT, 13, sums[3]],
            &[op::CONSTANT, UINT, 14, sums[4]],
            &[conditions[0], BOOL, 15],
            &[conditions[1], BOOL, 16],
            &[op::CONSTANT, UINT, 17, chosen],
            &[op::CONSTANT_COMPOSITE, 92, 18, 1, 17, 3],
            &[61, 1, 2, 3],
        ])
    }

    #[test]
    fn works_out_all_that_depends_on_a_constant() {
        let (yes, no) = (op::CONSTANT_TRUE, op::CONSTANT_FALSE);
        let set = expected([7, 5], [12, 10, 50, 25, 6], [yes, yes], 12);
        assert_eq!(freeze(&sample(), &[7, 99, 5]).unwrap(), set);
        let set = expected([4, 6], [10, 8, 48, 24, 6], [no, yes], 2);
        assert_eq!(freeze(&sample(), &[4, 99, 6, 99]).unwrap(), set);
        // There is nothing left to set.
        assert_eq!(freeze(&set, &[]).unwrap(), set);
    }

    #[test]
    fn knows_conditions_that_were_never_open() {
        for (condition, chosen) in [(op::CONSTANT_TRUE, 8), (op::CONSTANT_FALSE, 9)] {
            let start: [&[u32]; 5] = [
                &[op::TYPE_BOOL, BOOL],
                &[21, UINT, 32, 0],
                &[op::CONSTANT, UINT, 1, 8],
                &[op::CONSTANT, UINT, 2, 9],
                &[condition, BOOL, 3],
            ];
            let with = |last: &[u32]| module(&[&start[..], &[last]].concat());
            let frozen = freeze(&with(&[op::SPEC_CONSTANT_OP, UINT, 4, op::SELECT, 3, 1, 2]), &[]);
            assert_eq!(frozen.unwrap(), with(&[op::CONSTANT, UINT, 4, chosen]));
        }
    }

    /// A default in place of a value would develop another grain, and nobody would know why.
    #[test]
    fn wants_a_value_for_every_number() {
        for values in [&[][..], &[4], &[4, 99]] {
            let refused = freeze(&sample(), values);
            assert!(matches!(refused, Err(Error::Accelerator(_))), "{values:?}");
        }
        let unnumbered = module(&[&[op::SPEC_CONSTANT, UINT, 1, 7]]);
        assert_eq!(freeze(&unnumbered, &[4]).unwrap(), module(&[&[op::CONSTANT, UINT, 1, 7]]));
    }

    #[test]
    fn refuses_what_it_does_not_understand() {
        let sample = sample();
        let values = [7, 99, 5];
        for length in [0, HEADER - 1, HEADER + 2, sample.len() - 1] {
            assert!(freeze(&sample[..length], &values).is_err(), "{length} words");
        }
        // Such as one from a machine with the other byte order.
        let mut swapped = sample;
        swapped[0] = MAGIC.swap_bytes();
        assert!(matches!(freeze(&swapped, &values), Err(Error::Accelerator(_))));
        let constant: &[u32] = &[op::CONSTANT, UINT, 3, 0];
        for (what, wrong) in [
            ("no length", &[][..]),
            ("division by zero", &[op::SPEC_CONSTANT_OP, UINT, 4, op::DIVIDE, 3, 3]),
            ("an unknown operand", &[op::SPEC_CONSTANT_OP, UINT, 4, op::ADD, 3, 9]),
            ("another operation", &[op::SPEC_CONSTANT_OP, UINT, 4, 199, 3, 3]),
            ("64 bits", &[op::SPEC_CONSTANT, UINT, 4, 0, 0]),
            ("a condition", &[op::SPEC_CONSTANT_TRUE, BOOL, 4]),
        ] {
            let mut code = module(&[constant]);
            code.extend(if wrong.is_empty() {
                vec![0]
            } else {
                module(&[wrong])[HEADER..].to_vec()
            });
            assert!(matches!(freeze(&code, &[]), Err(Error::Accelerator(_))), "{what}");
        }
    }
}
