//! Converts exact numbers to doubles the way docs/SPEC.md requires: the input's exact value,
//! rounded once to the nearest double, ties to even.
//!
//! Every implementation and every engine connector goes through these steps instead of an
//! engine's own cast, so the same number lands in the same bucket everywhere. A sketch's
//! `add_i64`, `add_decimal` and `add_decimal_str` methods call these functions.

use crate::error::Error;
use std::cmp::Ordering;

/// The nearest double to a signed 64-bit integer, ties to even.
pub fn i64_to_f64(value: i64) -> f64 {
    // Rust defines this cast as IEEE 754 round to nearest, ties to even.
    value as f64
}

/// The nearest double to the decimal `unscaled × 10^(−scale)`, ties to even.
///
/// A value too large for a double gives positive or negative infinity, which a sketch skips like
/// any other infinity. A value too small gives zero, negative zero for a negative value. The
/// work is done in whole numbers, so the result does not depend on the platform.
///
/// An `i128` holds every decimal of up to 38 digits. For longer decimals use
/// [`decimal_str_to_f64`].
pub fn decimal_to_f64(unscaled: i128, scale: i32) -> f64 {
    let magnitude = unscaled.unsigned_abs();
    exact_decimal(unscaled < 0, BigUint::from_u128(magnitude), scale as i64)
}

/// The nearest double to the decimal number that `text` spells, ties to even, with the same
/// results as [`decimal_to_f64`] for too large and too small values.
///
/// The text is an optional sign, then digits with an optional decimal point, then an optional
/// exponent: `42`, `-12.50`, `+.5`, `6.02e23`, `1E-7`. There must be at least one digit, and no
/// spaces or other characters. It may have any number of digits, which suits types with no fixed
/// width such as PostgreSQL's `numeric`. Names such as `NaN` and `Infinity` are not numbers and
/// are refused; a connector skips those values itself.
///
/// Fails with [`Error::InvalidDecimal`] for any other text.
pub fn decimal_str_to_f64(text: &str) -> Result<f64, Error> {
    let bytes = text.as_bytes();
    let mut pos = 0;
    let negative = match bytes.first() {
        Some(b'-') => {
            pos = 1;
            true
        }
        Some(b'+') => {
            pos = 1;
            false
        }
        _ => false,
    };

    let mut digits: Vec<u8> = Vec::with_capacity(bytes.len());
    while pos < bytes.len() && bytes[pos].is_ascii_digit() {
        digits.push(bytes[pos] - b'0');
        pos += 1;
    }
    let mut fraction_digits: i64 = 0;
    if pos < bytes.len() && bytes[pos] == b'.' {
        pos += 1;
        while pos < bytes.len() && bytes[pos].is_ascii_digit() {
            digits.push(bytes[pos] - b'0');
            fraction_digits += 1;
            pos += 1;
        }
    }
    if digits.is_empty() {
        return Err(Error::InvalidDecimal);
    }

    let mut exponent: i64 = 0;
    if pos < bytes.len() && (bytes[pos] == b'e' || bytes[pos] == b'E') {
        pos += 1;
        let exponent_negative = match bytes.get(pos) {
            Some(b'-') => {
                pos += 1;
                true
            }
            Some(b'+') => {
                pos += 1;
                false
            }
            _ => false,
        };
        let start = pos;
        while pos < bytes.len() && bytes[pos].is_ascii_digit() {
            // Far beyond any exponent that matters, the value only needs to stay huge.
            exponent = (exponent * 10 + (bytes[pos] - b'0') as i64).min(1 << 40);
            pos += 1;
        }
        if pos == start {
            return Err(Error::InvalidDecimal);
        }
        if exponent_negative {
            exponent = -exponent;
        }
    }
    if pos != bytes.len() {
        return Err(Error::InvalidDecimal);
    }

    Ok(exact_decimal(
        negative,
        BigUint::from_decimal_digits(&digits),
        fraction_digits - exponent,
    ))
}

/// 10^0 to 10^22, every power of ten that a double holds exactly.
const EXACT_POWERS_OF_TEN: [f64; 23] = [
    1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16,
    1e17, 1e18, 1e19, 1e20, 1e21, 1e22,
];

/// The nearest double to `num × 10^(−scale)`, ties to even, with the sign applied.
fn exact_decimal(negative: bool, mut num: BigUint, scale: i64) -> f64 {
    let signed = |magnitude: f64| if negative { -magnitude } else { magnitude };
    if num.is_zero() {
        return 0.0;
    }

    // When the digits and the power of ten are both exact doubles, one IEEE multiply or divide
    // of the two is already the exact value rounded once.
    if (-22..=22).contains(&scale) {
        if let Some(small) = num.to_u64().filter(|&v| v <= 1 << 53) {
            let power = EXACT_POWERS_OF_TEN[scale.unsigned_abs() as usize];
            return signed(if scale >= 0 {
                small as f64 / power
            } else {
                small as f64 * power
            });
        }
    }

    // Bound the value by powers of ten first, so a huge scale never builds a huge power:
    // 10^low <= |value| < 10^high, using 0.30102 < log10(2) < 0.30103.
    let bits = num.bit_length() as i128;
    let high = (bits * 30103 + 99999) / 100000 - scale as i128;
    let low = ((bits - 1) * 30102) / 100000 - scale as i128;
    if low >= 309 {
        // At least 10^309, above the largest finite double.
        return signed(f64::INFINITY);
    }
    if high <= -324 {
        // Below 10^-324, less than half the smallest subnormal double.
        return signed(0.0);
    }

    let mut den = BigUint::from_u128(1);
    if scale > 0 {
        den.mul_pow10(scale as u64);
    } else if scale < 0 {
        num.mul_pow10(scale.unsigned_abs());
    }

    // q = floor(num × 2^shift / den), with shift chosen so that 2^54 <= q < 2^56: at least two
    // bits more than a double keeps. sticky records whether the division left a remainder.
    let shift = 55 - (num.bit_length() as i64 - den.bit_length() as i64);
    if shift >= 0 {
        num.shift_left(shift as u64);
    } else {
        den.shift_left(shift.unsigned_abs());
    }
    let (q, sticky) = num.divide_small_quotient(den);

    let length = 64 - q.leading_zeros() as i64; // 55 or 56
    let exponent = length - 1 - shift; // 2^exponent <= |value| < 2^(exponent + 1)
    if exponent > 1023 {
        return signed(f64::INFINITY);
    }
    // Low bits of q to round away: all but 53 for a normal double; for a subnormal, everything
    // below 2^-1074.
    let drop = if exponent >= -1022 {
        length - 53
    } else {
        shift - 1074
    };
    if drop > length + 1 {
        return signed(0.0); // below half the smallest subnormal
    }
    let mut mantissa = q >> drop;
    let rest = q & ((1u64 << drop) - 1);
    let half = 1u64 << (drop - 1);
    if rest > half || (rest == half && (sticky || mantissa & 1 == 1)) {
        mantissa += 1;
    }
    // mantissa is at most 2^53, so the cast is exact, and the multiply only moves the exponent:
    // it overflows to infinity exactly when the rounded value is 2^1024.
    signed(mantissa as f64 * power_of_two(drop - shift))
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

/// A whole number of any size, with just the operations the decimal conversion needs. Writing
/// these few here keeps the crate free of dependencies.
#[derive(Clone, Debug, PartialEq, Eq)]
struct BigUint {
    /// Base 2^32 digits, least significant first, with no zero at the top.
    limbs: Vec<u32>,
}

impl BigUint {
    fn from_u128(mut value: u128) -> BigUint {
        let mut limbs = Vec::with_capacity(4);
        while value != 0 {
            limbs.push(value as u32);
            value >>= 32;
        }
        BigUint { limbs }
    }

    /// The number spelled by decimal digits, each from 0 to 9, most significant first.
    fn from_decimal_digits(digits: &[u8]) -> BigUint {
        let mut out = BigUint {
            limbs: Vec::with_capacity(digits.len() / 9 + 1),
        };
        for chunk in digits.chunks(9) {
            let mut value: u32 = 0;
            let mut power: u32 = 1;
            for &digit in chunk {
                value = value * 10 + digit as u32;
                power *= 10;
            }
            out.mul_add_small(power, value);
        }
        out
    }

    fn is_zero(&self) -> bool {
        self.limbs.is_empty()
    }

    fn to_u64(&self) -> Option<u64> {
        match self.limbs.as_slice() {
            [] => Some(0),
            [low] => Some(*low as u64),
            [low, high] => Some((*high as u64) << 32 | *low as u64),
            _ => None,
        }
    }

    fn bit_length(&self) -> u64 {
        match self.limbs.last() {
            Some(top) => self.limbs.len() as u64 * 32 - top.leading_zeros() as u64,
            None => 0,
        }
    }

    /// self = self × factor + addend.
    fn mul_add_small(&mut self, factor: u32, addend: u32) {
        let mut carry = addend as u64;
        for limb in &mut self.limbs {
            let product = *limb as u64 * factor as u64 + carry;
            *limb = product as u32;
            carry = product >> 32;
        }
        if carry != 0 {
            self.limbs.push(carry as u32);
        }
    }

    /// self = self × 10^exponent.
    fn mul_pow10(&mut self, mut exponent: u64) {
        while exponent >= 9 {
            self.mul_add_small(1_000_000_000, 0);
            exponent -= 9;
        }
        if exponent > 0 {
            self.mul_add_small(10u32.pow(exponent as u32), 0);
        }
    }

    /// self = self × 2^bits.
    fn shift_left(&mut self, bits: u64) {
        if self.is_zero() || bits == 0 {
            return;
        }
        let whole = (bits / 32) as usize;
        let part = (bits % 32) as u32;
        if part != 0 {
            let mut carry: u32 = 0;
            for limb in &mut self.limbs {
                let shifted = (*limb as u64) << part | carry as u64;
                *limb = shifted as u32;
                carry = (shifted >> 32) as u32;
            }
            if carry != 0 {
                self.limbs.push(carry);
            }
        }
        if whole != 0 {
            let mut limbs = vec![0; whole];
            limbs.append(&mut self.limbs);
            self.limbs = limbs;
        }
    }

    /// self = floor(self / 2).
    fn halve(&mut self) {
        let mut carry: u32 = 0;
        for limb in self.limbs.iter_mut().rev() {
            let next = *limb & 1;
            *limb = *limb >> 1 | carry << 31;
            carry = next;
        }
        if self.limbs.last() == Some(&0) {
            self.limbs.pop();
        }
    }

    fn compare(&self, other: &BigUint) -> Ordering {
        self.limbs
            .len()
            .cmp(&other.limbs.len())
            .then_with(|| self.limbs.iter().rev().cmp(other.limbs.iter().rev()))
    }

    /// self = self − other, which must not be larger.
    fn subtract(&mut self, other: &BigUint) {
        let mut borrow: u64 = 0;
        for (j, limb) in self.limbs.iter_mut().enumerate() {
            let take = *other.limbs.get(j).unwrap_or(&0) as u64 + borrow;
            let have = *limb as u64;
            if have >= take {
                *limb = (have - take) as u32;
                borrow = 0;
            } else {
                *limb = (have + (1 << 32) - take) as u32;
                borrow = 1;
            }
        }
        debug_assert_eq!(borrow, 0);
        while self.limbs.last() == Some(&0) {
            self.limbs.pop();
        }
    }

    /// floor(self / divisor), and whether the division left a remainder. The quotient must be
    /// below 2^56, which lets plain shift-and-subtract division find it one bit at a time.
    fn divide_small_quotient(mut self, mut divisor: BigUint) -> (u64, bool) {
        divisor.shift_left(55);
        let mut quotient: u64 = 0;
        for bit in (0..56).rev() {
            if self.compare(&divisor) != Ordering::Less {
                self.subtract(&divisor);
                quotient |= 1 << bit;
            }
            divisor.halve();
        }
        (quotient, !self.is_zero())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn integers_round_to_even() {
        assert_eq!(i64_to_f64((1 << 53) + 1), 9007199254740992.0);
        assert_eq!(i64_to_f64((1 << 53) + 3), 9007199254740996.0);
        assert_eq!(i64_to_f64(i64::MIN), -9223372036854775808.0);
    }

    #[test]
    fn decimals() {
        assert_eq!(decimal_to_f64(101, 2), 1.01);
        assert_eq!(decimal_to_f64(-1999, 2), -19.99);
        assert_eq!(decimal_to_f64(0, 5).to_bits(), 0.0f64.to_bits());
        assert_eq!(decimal_to_f64(1, -309), f64::INFINITY);
        assert_eq!(decimal_to_f64(-1, -309), f64::NEG_INFINITY);
        assert_eq!(decimal_to_f64(-1, 400).to_bits(), (-0.0f64).to_bits());
        assert_eq!(decimal_to_f64(i128::MAX, 0), 1.7014118346046923e38);
        assert_eq!(decimal_to_f64(i128::MIN, 38), -1.7014118346046923);
        assert_eq!(decimal_to_f64(5, 324), 5e-324);
        assert_eq!(decimal_to_f64(17976931348623157, -292), f64::MAX);
    }

    #[test]
    fn decimal_text() {
        assert_eq!(decimal_str_to_f64("1.01").unwrap(), 1.01);
        assert_eq!(decimal_str_to_f64("-12.50").unwrap(), -12.5);
        assert_eq!(decimal_str_to_f64("+.5").unwrap(), 0.5);
        assert_eq!(decimal_str_to_f64("5.").unwrap(), 5.0);
        assert_eq!(decimal_str_to_f64("6.02e23").unwrap(), 6.02e23);
        assert_eq!(decimal_str_to_f64("1E-7").unwrap(), 1e-7);
        assert_eq!(decimal_str_to_f64("000123.4500").unwrap(), 123.45);
        assert_eq!(
            decimal_str_to_f64("1e999999999999999999999").unwrap(),
            f64::INFINITY
        );
        assert_eq!(decimal_str_to_f64("1e-999999999999999999999").unwrap(), 0.0);
        assert_eq!(decimal_str_to_f64("0e999999999999999999999").unwrap(), 0.0);
        let long = format!("0.{}1", "0".repeat(400));
        assert_eq!(decimal_str_to_f64(&long).unwrap(), 0.0);
        let nines = "9".repeat(400);
        assert_eq!(decimal_str_to_f64(&nines).unwrap(), f64::INFINITY);
        assert_eq!(decimal_str_to_f64(&format!("{nines}e-400")).unwrap(), 1.0);
        for bad in [
            "", "-", ".", "e5", "1e", "1e+", "1 ", " 1", "1,5", "0x10", "NaN", "Infinity", "1.2.3",
            "१",
        ] {
            assert_eq!(
                decimal_str_to_f64(bad),
                Err(Error::InvalidDecimal),
                "{bad:?}"
            );
        }
    }

    #[test]
    fn text_and_whole_number_forms_agree() {
        let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
        let mut next = || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state
        };
        for _ in 0..20_000 {
            let unscaled = ((next() as u128) << 64 | next() as u128) as i128 >> (next() % 128);
            let scale = (next() % 800) as i32 - 400;
            let text = format!("{unscaled}e{}", -(scale as i64));
            let from_text = decimal_str_to_f64(&text).unwrap();
            let direct = decimal_to_f64(unscaled, scale);
            assert_eq!(from_text.to_bits(), direct.to_bits(), "{text}");
            // The standard library's parser is also correctly rounded, so it must agree whenever
            // the result is not a zero (whose sign it takes from the text, not the value).
            if direct != 0.0 {
                assert_eq!(
                    text.parse::<f64>().unwrap().to_bits(),
                    direct.to_bits(),
                    "{text}"
                );
            }
        }
    }
}
