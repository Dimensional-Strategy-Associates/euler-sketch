//! Exact whole-number arithmetic for the bounds, sums and tests: a result is formed exactly and
//! rounded once to a double (see "Bounds, sums and subtraction" in docs/SPEC.md).
//!
//! The numbers here reach a few thousand bits, so they are held as vectors of 64-bit words.
//! Writing the handful of operations needed keeps the crate free of dependencies.

use std::cmp::Ordering;

/// How [`ratio`] rounds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Rounding {
    /// To the nearest double, ties to even.
    Nearest,
    /// Toward minus infinity: a lower bound.
    Down,
    /// Toward plus infinity: an upper bound.
    Up,
}

/// Every double is a whole number times 2^−1074.
pub(crate) const DOUBLE_SCALE: i64 = -1074;

/// A whole number of any size, zero or above. Words are little-endian with no leading zeros.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub(crate) struct Natural {
    words: Vec<u64>,
}

impl Natural {
    pub(crate) fn zero() -> Natural {
        Natural { words: Vec::new() }
    }

    pub(crate) fn from_u64(value: u64) -> Natural {
        let mut out = Natural { words: vec![value] };
        out.trim();
        out
    }

    pub(crate) fn from_u128(value: u128) -> Natural {
        let mut out = Natural {
            words: vec![value as u64, (value >> 64) as u64],
        };
        out.trim();
        out
    }

    /// The whole number |d| × 2^1074, exactly. `d` must be finite.
    pub(crate) fn scaled(d: f64) -> Natural {
        let bits = d.to_bits();
        let exponent = (bits >> 52) & 0x7ff;
        let fraction = bits & 0x000f_ffff_ffff_ffff;
        if exponent == 0 {
            Natural::from_u64(fraction)
        } else {
            Natural::from_u64(fraction | (1 << 52)).shl(exponent - 1)
        }
    }

    fn trim(&mut self) {
        while self.words.last() == Some(&0) {
            self.words.pop();
        }
    }

    pub(crate) fn is_zero(&self) -> bool {
        self.words.is_empty()
    }

    pub(crate) fn bit_length(&self) -> u64 {
        match self.words.last() {
            None => 0,
            Some(top) => self.words.len() as u64 * 64 - top.leading_zeros() as u64,
        }
    }

    pub(crate) fn add(&self, other: &Natural) -> Natural {
        let (long, short) = if self.words.len() >= other.words.len() {
            (self, other)
        } else {
            (other, self)
        };
        let mut words = Vec::with_capacity(long.words.len() + 1);
        let mut carry = 0u128;
        for (i, &word) in long.words.iter().enumerate() {
            let sum = word as u128 + short.words.get(i).copied().unwrap_or(0) as u128 + carry;
            words.push(sum as u64);
            carry = sum >> 64;
        }
        if carry != 0 {
            words.push(carry as u64);
        }
        Natural { words }
    }

    /// `self − other`. `other` must not be larger.
    pub(crate) fn sub(&self, other: &Natural) -> Natural {
        debug_assert!(self.cmp(other) != Ordering::Less);
        let mut words = Vec::with_capacity(self.words.len());
        let mut borrow = false;
        for (i, &word) in self.words.iter().enumerate() {
            let (d1, b1) = word.overflowing_sub(other.words.get(i).copied().unwrap_or(0));
            let (d2, b2) = d1.overflowing_sub(borrow as u64);
            words.push(d2);
            borrow = b1 || b2;
        }
        let mut out = Natural { words };
        out.trim();
        out
    }

    /// |self − other|, and whether self is the smaller.
    pub(crate) fn abs_diff(&self, other: &Natural) -> (Natural, bool) {
        if self.cmp(other) == Ordering::Less {
            (other.sub(self), true)
        } else {
            (self.sub(other), false)
        }
    }

    pub(crate) fn mul(&self, other: &Natural) -> Natural {
        if self.is_zero() || other.is_zero() {
            return Natural::zero();
        }
        let mut words = vec![0u64; self.words.len() + other.words.len()];
        for (i, &a) in self.words.iter().enumerate() {
            let mut carry = 0u128;
            for (j, &b) in other.words.iter().enumerate() {
                let t = a as u128 * b as u128 + words[i + j] as u128 + carry;
                words[i + j] = t as u64;
                carry = t >> 64;
            }
            words[i + other.words.len()] = carry as u64;
        }
        let mut out = Natural { words };
        out.trim();
        out
    }

    pub(crate) fn mul_u64(&self, factor: u64) -> Natural {
        self.mul(&Natural::from_u64(factor))
    }

    pub(crate) fn shl(&self, bits: u64) -> Natural {
        if self.is_zero() {
            return Natural::zero();
        }
        let whole = (bits / 64) as usize;
        let part = (bits % 64) as u32;
        let mut words = vec![0u64; whole];
        if part == 0 {
            words.extend_from_slice(&self.words);
        } else {
            let mut carry = 0u64;
            for &word in &self.words {
                words.push((word << part) | carry);
                carry = word >> (64 - part);
            }
            if carry != 0 {
                words.push(carry);
            }
        }
        Natural { words }
    }

    pub(crate) fn cmp(&self, other: &Natural) -> Ordering {
        self.words
            .len()
            .cmp(&other.words.len())
            .then_with(|| self.words.iter().rev().cmp(other.words.iter().rev()))
    }

    /// floor(self / divisor) and whether a remainder is left. The quotient must be below 2^62.
    fn divide_small_quotient(&self, divisor: &Natural) -> (u64, bool) {
        let mut rest = self.clone();
        let mut quotient = 0u64;
        for bit in (0..62).rev() {
            let step = divisor.shl(bit);
            if rest.cmp(&step) != Ordering::Less {
                rest = rest.sub(&step);
                quotient |= 1 << bit;
            }
        }
        debug_assert!(rest.cmp(divisor) == Ordering::Less);
        (quotient, !rest.is_zero())
    }
}

/// 2^e as a double, for e from −1074 to 1023.
fn power_of_two(e: i64) -> f64 {
    debug_assert!((-1074..=1023).contains(&e));
    if e >= -1022 {
        f64::from_bits(((e + 1023) as u64) << 52)
    } else {
        f64::from_bits(1u64 << (e + 1074))
    }
}

/// The exact number `± numerator / denominator × 2^exponent` rounded once to a double.
/// `denominator` must not be zero.
///
/// With [`Rounding::Nearest`] the result is infinite when the magnitude is at or above
/// 2^1024 − 2^970. With [`Rounding::Down`] and [`Rounding::Up`] it is infinite whenever the
/// exact magnitude is above the largest finite double, in either direction, so a caller can
/// treat every infinity as "too large". A zero result is always +0.0.
pub(crate) fn ratio(
    negative: bool,
    numerator: &Natural,
    denominator: &Natural,
    exponent: i64,
    rounding: Rounding,
) -> f64 {
    if numerator.is_zero() {
        return 0.0;
    }
    // Rounding of the magnitude: to nearest, toward zero or away from zero.
    let nearest = rounding == Rounding::Nearest;
    let away = (rounding == Rounding::Up && !negative) || (rounding == Rounding::Down && negative);

    // q = floor(num × 2^shift / den), with shift chosen so that 2^54 <= q < 2^56: at least two
    // bits more than a double keeps. sticky records whether the division left a remainder.
    let shift = 55 - (numerator.bit_length() as i64 - denominator.bit_length() as i64);
    let (q, sticky) = if shift >= 0 {
        numerator
            .shl(shift as u64)
            .divide_small_quotient(denominator)
    } else {
        numerator.divide_small_quotient(&denominator.shl((-shift) as u64))
    };

    let length = 64 - q.leading_zeros() as i64; // 55 or 56
                                                // The magnitude is (q + a fraction) × 2^scale, and 2^top <= magnitude < 2^(top + 1).
    let scale = exponent - shift;
    let top = length - 1 + scale;
    let magnitude = if top > 1023 {
        f64::INFINITY
    } else {
        // Low bits of q to round away: all but 53 for a normal double; for a subnormal,
        // everything below 2^-1074.
        let drop = if top >= -1022 {
            length - 53
        } else {
            -1074 - scale
        };
        let mut mantissa;
        let inexact;
        let up;
        if drop > length + 1 {
            // Below a quarter of the smallest subnormal.
            mantissa = 0;
            inexact = true;
            up = away;
        } else {
            mantissa = q >> drop;
            let rest = q & ((1u64 << drop) - 1);
            let half = 1u64 << (drop - 1);
            inexact = rest != 0 || sticky;
            up = if nearest {
                rest > half || (rest == half && (sticky || mantissa & 1 == 1))
            } else {
                away && inexact
            };
        }
        if up {
            mantissa += 1;
        }
        // mantissa is at most 2^53, so the cast is exact, and the multiplication only moves the
        // exponent: it overflows to infinity exactly when the rounded value is 2^1024.
        let rounded = mantissa as f64 * power_of_two(scale + drop);
        if !nearest && !away && inexact && rounded == f64::MAX {
            // Rounded toward zero onto the largest finite double: the exact magnitude is above.
            f64::INFINITY
        } else {
            rounded
        }
    };
    // A result that rounds to zero is +0.0, whatever the sign of the exact number.
    if negative && magnitude != 0.0 {
        -magnitude
    } else {
        magnitude
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(value: u128) -> Natural {
        Natural::from_u128(value)
    }

    #[test]
    fn arithmetic() {
        let a = n(u128::MAX);
        let b = n(12_345_678_901_234_567_890);
        assert_eq!(a.add(&b).sub(&b), a);
        assert_eq!(a.mul(&b).bit_length(), 128 + 64);
        assert_eq!(n(6).mul(&n(7)), n(42));
        assert_eq!(n(1).shl(130).bit_length(), 131);
        assert_eq!(n(3).shl(64), n(3 << 64));
        assert_eq!(n(5).abs_diff(&n(9)), (n(4), true));
        assert_eq!(n(9).abs_diff(&n(5)), (n(4), false));
        assert!(Natural::zero().is_zero());
        assert_eq!(n(0), Natural::zero());
        assert_eq!(a.mul(&Natural::zero()), Natural::zero());
        assert_eq!(n(1 << 70).cmp(&n(1 << 69)), Ordering::Greater);
    }

    #[test]
    fn scaled_is_exact() {
        assert_eq!(Natural::scaled(0.0), Natural::zero());
        assert_eq!(Natural::scaled(f64::from_bits(1)), n(1));
        assert_eq!(Natural::scaled(1.0), n(1).shl(1074));
        assert_eq!(Natural::scaled(-1.5), n(3).shl(1073));
        assert_eq!(Natural::scaled(f64::MAX), n((1 << 53) - 1).shl(971 + 1074));
    }

    #[test]
    fn simple_ratios() {
        let one = n(1);
        let three = n(3);
        let third_down = f64::from_bits(0x3fd5_5555_5555_5555);
        let third_up = f64::from_bits(0x3fd5_5555_5555_5556);
        assert_eq!(
            ratio(false, &Natural::zero(), &three, 0, Rounding::Down),
            0.0
        );
        assert_eq!(ratio(false, &one, &n(2), 0, Rounding::Up), 0.5);
        assert_eq!(ratio(false, &one, &three, 0, Rounding::Nearest), third_down);
        assert_eq!(ratio(false, &one, &three, 0, Rounding::Down), third_down);
        assert_eq!(ratio(false, &one, &three, 0, Rounding::Up), third_up);
        assert_eq!(ratio(true, &one, &three, 0, Rounding::Down), -third_up);
        assert_eq!(ratio(true, &one, &three, 0, Rounding::Up), -third_down);
        // Below the smallest subnormal.
        let tiny = f64::from_bits(1);
        assert_eq!(ratio(false, &one, &three, -1074, Rounding::Down), 0.0);
        assert_eq!(ratio(false, &one, &three, -1074, Rounding::Up), tiny);
        assert_eq!(ratio(false, &one, &three, -2000, Rounding::Nearest), 0.0);
        assert_eq!(ratio(false, &one, &three, -2000, Rounding::Up), tiny);
        assert_eq!(ratio(true, &one, &three, -2000, Rounding::Down), -tiny);
        // A negative number that rounds to zero is +0.0.
        assert_eq!(ratio(true, &one, &three, -2000, Rounding::Up).to_bits(), 0);
        assert_eq!(
            ratio(true, &one, &three, -2000, Rounding::Nearest).to_bits(),
            0
        );
        // Around the largest finite double.
        let max = Natural::scaled(f64::MAX);
        assert_eq!(ratio(false, &max, &one, -1074, Rounding::Down), f64::MAX);
        assert_eq!(ratio(false, &max, &one, -1074, Rounding::Up), f64::MAX);
        let above = max.add(&one);
        assert_eq!(
            ratio(false, &above, &one, -1074, Rounding::Nearest),
            f64::MAX
        );
        assert_eq!(
            ratio(false, &above, &one, -1074, Rounding::Down),
            f64::INFINITY
        );
        assert_eq!(
            ratio(false, &above, &one, -1074, Rounding::Up),
            f64::INFINITY
        );
        assert_eq!(
            ratio(true, &above, &one, -1074, Rounding::Up),
            f64::NEG_INFINITY
        );
        // 2^1024 − 2^970 is the first magnitude with no finite nearest double.
        let limit = one.shl(1024 + 1074).sub(&one.shl(970 + 1074));
        assert_eq!(
            ratio(false, &limit, &one, -1074, Rounding::Nearest),
            f64::INFINITY
        );
        assert_eq!(
            ratio(false, &limit.sub(&one), &one, -1074, Rounding::Nearest),
            f64::MAX
        );
        // Ties go to even.
        let tie = n((1 << 54) + 1); // 2^54 + 1 needs 55 bits
        assert_eq!(
            ratio(false, &tie, &one, 0, Rounding::Nearest),
            (1u64 << 54) as f64
        );
        let tie = n((1 << 54) + 3);
        assert_eq!(
            ratio(false, &tie, &one, 0, Rounding::Nearest),
            ((1u64 << 54) + 4) as f64
        );
    }
}
