use crate::codec;
use crate::convert;
use crate::error::Error;
use crate::fdlibm;
use crate::store::Store;
use crate::text;

mod analysis;

pub use analysis::{
    CountBounds, MannWhitney, QuantileWithBounds, RankBounds, ThresholdTest, ValueWithBounds,
};

/// The largest count a single bucket, or the zero count, may hold: 2^56 − 1.
pub(crate) const MAX_BUCKET_COUNT: u64 = (1 << 56) - 1;

/// The largest total count a sketch may hold: 2^63 − 1.
pub(crate) const MAX_TOTAL_COUNT: u64 = i64::MAX as u64;

/// The smallest normal double, 2^−1022.
const MIN_NORMAL: f64 = 2.2250738585072014e-308;

/// EulerSketch v1: a relative-error quantile sketch with exact merges and one canonical byte
/// format. This is the general type, which accepts any whole scaling factor m from 1 to 32,768;
/// [`LadderEulerSketch`](crate::LadderEulerSketch) is the type most users want, and takes an
/// accuracy level instead.
///
/// Three terms describe one thing, a sketch's maximum relative error (see "Accuracy vocabulary"
/// in docs/SPEC.md). The *scaling factor* m is what the bytes store and what this type takes.
/// The *accuracy* α is the error itself as a number, such as 0.01. The *accuracy level* is a
/// whole number from 1 to 16 that names the ladder of factors that are powers of two: level L
/// means m = 2^(L − 1), and level 5 is m = 16, about 1%.
///
/// The arithmetic in this type follows the "Exact steps (normative)" of docs/SPEC.md and must
/// not be rearranged: every implementation has to agree bit for bit. Logarithms and exponentials
/// come from [`fdlibm`](crate::fdlibm); `f64::ln`, `f64::exp`, `f64::powf` and `f64::mul_add`
/// must never be used here.
#[derive(Clone, Debug)]
pub struct EulerSketch {
    m: u32,
    s: f64,
    gamma: f64,
    zero_threshold: f64,
    c: f64,
    min_index: i32,
    max_index: i32,
    pub(crate) zero_count: u64,
    pub(crate) positive: Store,
    pub(crate) negative: Store,
    pub(crate) total: u64,
}

/// α(m): the accuracy a sketch with scaling factor m reports, by the spec's exact steps.
pub(crate) fn accuracy_of(scaling_factor: u32) -> f64 {
    let gamma = fdlibm::exp(1.0 / (scaling_factor as f64 * 3.125));
    (gamma - 1.0) / (gamma + 1.0)
}

impl EulerSketch {
    /// The smallest scaling factor, 1 (about 16%).
    pub const MIN_SCALING_FACTOR: u32 = 1;
    /// The largest scaling factor, 32,768 (about 0.0005%).
    pub const MAX_SCALING_FACTOR: u32 = 32_768;
    /// m = 16, about 1% relative accuracy.
    pub const DEFAULT_SCALING_FACTOR: u32 = 16;

    /// Creates an empty sketch.
    ///
    /// `scaling_factor` is the whole-number scaling factor m, from 1 to 32,768. It is not an
    /// accuracy level; to create a sketch from a level, use
    /// [`LadderEulerSketch::of_accuracy_level`](crate::LadderEulerSketch::of_accuracy_level).
    pub fn new(scaling_factor: u32) -> Result<EulerSketch, Error> {
        if !(Self::MIN_SCALING_FACTOR..=Self::MAX_SCALING_FACTOR).contains(&scaling_factor) {
            return Err(Error::InvalidScalingFactor(scaling_factor));
        }
        let mut sketch = EulerSketch {
            m: 0,
            s: 0.0,
            gamma: 0.0,
            zero_threshold: 0.0,
            c: 0.0,
            min_index: 0,
            max_index: 0,
            zero_count: 0,
            positive: Store::new(),
            negative: Store::new(),
            total: 0,
        };
        sketch.set_scaling_factor(scaling_factor);
        Ok(sketch)
    }

    /// Creates an empty sketch with the smallest m that is at least as accurate as requested.
    pub fn for_accuracy(relative_accuracy: f64) -> Result<EulerSketch, Error> {
        EulerSketch::new(Self::scaling_factor_for(relative_accuracy)?)
    }

    /// The smallest scaling factor m from 1 to 32,768 whose own accuracy α(m) is at most
    /// `relative_accuracy`, so the accuracy a sketch reports maps back to its own factor.
    ///
    /// Fails if α is NaN, 0 or less, or 1 or more, or below α(32,768); the request is never
    /// clamped.
    pub fn scaling_factor_for(relative_accuracy: f64) -> Result<u32, Error> {
        let a = relative_accuracy;
        // Written so that NaN fails both tests.
        #[allow(clippy::neg_cmp_op_on_partial_ord)]
        if !(a > 0.0 && a < 1.0) || !(accuracy_of(Self::MAX_SCALING_FACTOR) <= a) {
            return Err(Error::InvalidAccuracy(a));
        }
        // α(m) falls strictly as m grows, so binary search finds the smallest m with α(m) <= a.
        let mut lo = Self::MIN_SCALING_FACTOR; // the answer is in lo..=hi
        let mut hi = Self::MAX_SCALING_FACTOR;
        while lo < hi {
            let mid = (lo + hi) / 2;
            if accuracy_of(mid) <= a {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        Ok(lo)
    }

    /// Sets m and everything derived from it. The factor must already be in range.
    fn set_scaling_factor(&mut self, scaling_factor: u32) {
        self.m = scaling_factor;
        self.s = scaling_factor as f64 * 3.125;
        self.gamma = fdlibm::exp(1.0 / self.s);
        self.zero_threshold = self.gamma * MIN_NORMAL;
        self.c = (2.0 * self.gamma) / (self.gamma + 1.0);
        self.min_index = (fdlibm::log(MIN_NORMAL) * self.s).floor() as i32;
        self.max_index = (fdlibm::log(f64::MAX) * self.s).floor() as i32;
    }

    /// lo: the lowest valid bucket index for this m, floor(log(smallest normal double) × s).
    pub(crate) fn min_index(&self) -> i32 {
        self.min_index
    }

    /// hi: the highest valid bucket index for this m, floor(log(largest finite double) × s).
    pub(crate) fn max_index(&self) -> i32 {
        self.max_index
    }

    /// The scaling factor m. A merge with a coarser sketch lowers it.
    pub fn scaling_factor(&self) -> u32 {
        self.m
    }

    /// The relative accuracy α = (γ − 1) / (γ + 1).
    pub fn relative_accuracy(&self) -> f64 {
        (self.gamma - 1.0) / (self.gamma + 1.0)
    }

    /// The accuracy level, 1 to 16, when the scaling factor is on the ladder (a power of two):
    /// level L means m = 2^(L − 1). `None` for any other factor, which has no level.
    pub fn accuracy_level(&self) -> Option<u32> {
        if self.m.is_power_of_two() {
            Some(self.m.trailing_zeros() + 1)
        } else {
            None
        }
    }

    /// The total number of values counted. It never exceeds 2^63 − 1, so it also fits a signed
    /// 64-bit integer.
    pub fn count(&self) -> u64 {
        self.total
    }

    /// Whether the sketch holds no values.
    pub fn is_empty(&self) -> bool {
        self.total == 0
    }

    /// The bucket index of a magnitude above the zero threshold: floor(log(|v|) × s).
    #[inline]
    fn index(&self, magnitude: f64) -> i32 {
        let x = fdlibm::log(magnitude) * self.s;
        // floor(x) without a call into the math library: the cast truncates toward zero, which
        // is one too high for a negative x that is not whole. Every x here is finite and far
        // inside the 32-bit range, so this is exactly floor.
        let truncated = x as i32;
        let index = if truncated as f64 > x {
            truncated - 1
        } else {
            truncated
        };
        debug_assert_eq!(index as f64, x.floor());
        index
    }

    /// The value reported for bucket i: exp(i / s) × c, or the largest finite double when that
    /// product overflows to infinity in the highest buckets.
    fn value(&self, index: i32) -> f64 {
        let v = fdlibm::exp(index as f64 / self.s) * self.c;
        if v.is_infinite() {
            f64::MAX
        } else {
            v
        }
    }

    /// Adds one value. NaN and infinities are skipped.
    ///
    /// Fails, leaving the sketch unchanged, if a bucket would reach 2^56 or the total would
    /// exceed 2^63 − 1.
    #[inline]
    pub fn add(&mut self, value: f64) -> Result<(), Error> {
        self.add_n(value, 1)
    }

    /// Adds a value `count` times. NaN and infinities are skipped, and a count of 0 adds
    /// nothing.
    ///
    /// Fails, leaving the sketch unchanged, if a bucket would reach 2^56 or the total would
    /// exceed 2^63 − 1.
    pub fn add_n(&mut self, value: f64, count: u64) -> Result<(), Error> {
        if count == 0 || !value.is_finite() {
            return Ok(());
        }
        if count > MAX_TOTAL_COUNT - self.total {
            return Err(Error::TotalOverflow);
        }
        let magnitude = value.abs();
        if magnitude <= self.zero_threshold {
            if count > MAX_BUCKET_COUNT - self.zero_count {
                return Err(Error::CountLimit);
            }
            self.zero_count += count;
        } else if value > 0.0 {
            self.positive.add(self.index(magnitude), count)?;
        } else {
            self.negative.add(self.index(magnitude), count)?;
        }
        self.total += count;
        Ok(())
    }

    /// Adds one whole number, as the nearest double to it (ties to even). Engine connectors
    /// call this for integer columns instead of casting.
    pub fn add_i64(&mut self, value: i64) -> Result<(), Error> {
        self.add(convert::i64_to_f64(value))
    }

    /// Adds one decimal, `unscaled × 10^(−scale)`, as the nearest double to its exact value
    /// (ties to even). Engine connectors call this for decimal columns instead of casting.
    ///
    /// An `i128` holds every decimal of up to 38 digits, the widest in Spark and Trino. For
    /// longer decimals use [`EulerSketch::add_decimal_str`].
    pub fn add_decimal(&mut self, unscaled: i128, scale: i32) -> Result<(), Error> {
        self.add(convert::decimal_to_f64(unscaled, scale))
    }

    /// Adds one decimal given as text, such as `-12.50` or `6.02e23`, as the nearest double to
    /// the exact number the text spells (ties to even). The text may have any number of digits,
    /// which suits types with no fixed width such as PostgreSQL's `numeric`. A decimal too large
    /// for a double is skipped, as an infinity is.
    ///
    /// Fails with [`Error::InvalidDecimal`] if the text is not a decimal number; see
    /// [`convert::decimal_str_to_f64`] for the accepted form.
    pub fn add_decimal_str(&mut self, text: &str) -> Result<(), Error> {
        self.add(convert::decimal_str_to_f64(text)?)
    }

    /// Merges `other` into this sketch. One scaling factor must be a whole multiple of the
    /// other; the result keeps the coarser (smaller) factor, so this sketch's factor drops when
    /// `other` is coarser. `other` is not modified.
    ///
    /// Fails, leaving this sketch unchanged, if neither factor divides the other, if a count
    /// would reach 2^56, or if the total would exceed 2^63 − 1.
    pub fn merge(&mut self, other: &EulerSketch) -> Result<(), Error> {
        if self.m % other.m != 0 && other.m % self.m != 0 {
            return Err(Error::IncompatibleFactors(self.m, other.m));
        }
        if other.total > MAX_TOTAL_COUNT - self.total {
            return Err(Error::TotalOverflow);
        }
        if other.zero_count > MAX_BUCKET_COUNT - self.zero_count {
            return Err(Error::CountLimit);
        }
        let target = self.m.min(other.m);

        // The other sketch's stores at the target factor, folded only when it is the finer one.
        let folded_other;
        let (other_positive, other_negative) = if other.m > target {
            let k = other.m / target;
            folded_other = (other.positive.folded(k)?, other.negative.folded(k)?);
            (&folded_other.0, &folded_other.1)
        } else {
            (&other.positive, &other.negative)
        };

        if self.m > target {
            // Fold into fresh stores, so a failure leaves this sketch untouched.
            let k = self.m / target;
            let mut positive = self.positive.folded(k)?;
            let mut negative = self.negative.folded(k)?;
            positive.add_all(other_positive)?;
            negative.add_all(other_negative)?;
            self.positive = positive;
            self.negative = negative;
            self.set_scaling_factor(target);
        } else {
            // Adding in place: check everything first, for the same reason.
            self.positive.check_add_all(other_positive)?;
            self.negative.check_add_all(other_negative)?;
            self.positive.add_all(other_positive)?;
            self.negative.add_all(other_negative)?;
        }
        self.zero_count += other.zero_count;
        self.total += other.total;
        Ok(())
    }

    /// The value at quantile q, or `None` for a sketch with no values.
    ///
    /// The spec defines the answer by a walk from the most negative bucket upward. For q above
    /// 0.5 this walks from the most positive bucket downward instead, which usually reaches the
    /// answer sooner; both walks always select the same bucket.
    ///
    /// Fails if q is NaN or outside 0 to 1, even for an empty sketch.
    pub fn quantile(&self, q: f64) -> Result<Option<f64>, Error> {
        if !(0.0..=1.0).contains(&q) {
            return Err(Error::InvalidQuantile(q));
        }
        if self.total == 0 {
            return Ok(None);
        }
        let rank = q * (self.total - 1) as f64;
        Ok(Some(if q > 0.5 {
            self.walk_down(rank)
        } else {
            self.walk_up(rank)
        }))
    }

    /// The values at several quantiles, in the order given. Every q is checked before any is
    /// answered, so one invalid q fails the whole call.
    pub fn quantiles(&self, qs: &[f64]) -> Result<Vec<Option<f64>>, Error> {
        if let Some(&bad) = qs.iter().find(|q| !(0.0..=1.0).contains(*q)) {
            return Err(Error::InvalidQuantile(bad));
        }
        qs.iter().map(|&q| self.quantile(q)).collect()
    }

    /// The spec's walk: negative store from its highest index down, the zero count, then the
    /// positive store from its lowest index up, stopping at the first bucket whose running
    /// total, as a double, exceeds the rank. The sketch must not be empty.
    pub(crate) fn walk_up(&self, rank: f64) -> f64 {
        let mut running: u64 = 0;
        let neg = self.negative.sorted_keys();
        for &key in neg.iter().rev() {
            running += self.negative.get(key);
            if running as f64 > rank {
                return -self.value(key);
            }
        }
        if self.zero_count > 0 {
            running += self.zero_count;
            if running as f64 > rank {
                return 0.0;
            }
        }
        let pos = self.positive.sorted_keys();
        for &key in pos {
            running += self.positive.get(key);
            if running as f64 > rank {
                return self.value(key);
            }
        }
        // Only reachable when the total is above 2^53: use the last bucket of the walk.
        if let Some(&last) = pos.last() {
            self.value(last)
        } else if self.zero_count > 0 {
            0.0
        } else {
            -self.value(neg[0])
        }
    }

    /// The same walk in reverse, selecting exactly the bucket [`EulerSketch::walk_up`] selects.
    ///
    /// Number the buckets 1 to n in the spec's order and let C(j) be the running total through
    /// bucket j, with C(0) = 0. The spec picks the first j whose C(j), as a double, exceeds the
    /// rank, or bucket n if none does. Converting to a double never reorders totals, so that
    /// test is false up to some bucket and true from there on. The answer is therefore the
    /// highest j whose predecessor fails the test: walking down from n, stop at the first bucket
    /// where C(j − 1), as a double, does not exceed the rank. C(j − 1) is the exact total minus
    /// the counts of bucket j and everything above it, in whole numbers, so no rounding differs
    /// from the upward walk. If no bucket passes the test at all, C(n − 1) fails it and bucket n
    /// is returned, which is the spec's fallback; C(0) = 0 never exceeds a rank, so the walk
    /// always stops.
    pub(crate) fn walk_down(&self, rank: f64) -> f64 {
        let mut below: u64 = self.total; // C(j − 1) once bucket j's count has been taken off
        for &key in self.positive.sorted_keys().iter().rev() {
            below -= self.positive.get(key);
            if below as f64 <= rank {
                return self.value(key);
            }
        }
        if self.zero_count > 0 {
            below -= self.zero_count;
            if below as f64 <= rank {
                return 0.0;
            }
        }
        for &key in self.negative.sorted_keys() {
            below -= self.negative.get(key);
            if below as f64 <= rank {
                return -self.value(key);
            }
        }
        unreachable!("bucket counts do not add up to the total");
    }

    /// Encodes this sketch in its canonical byte form: the same sketch always gives the same
    /// bytes.
    pub fn encode(&self) -> Vec<u8> {
        codec::encode(self)
    }

    /// Decodes a sketch. Well-formed but non-canonical bytes are accepted.
    ///
    /// Fails with [`Error::Malformed`] if the bytes are not a well-formed v1 sketch.
    pub fn decode(bytes: &[u8]) -> Result<EulerSketch, Error> {
        codec::decode(bytes)
    }

    /// This sketch's text form, for copying between engines and languages: the canonical bytes
    /// in standard Base64 with padding, on one line.
    pub fn to_text(&self) -> String {
        text::encode(&self.encode())
    }

    /// Reads a sketch from its text form. Spaces and line breaks are ignored; what remains must
    /// be padded standard Base64, and the bytes it holds are then read as
    /// [`EulerSketch::decode`] reads them.
    ///
    /// Fails with [`Error::Malformed`] if the text is not Base64 or the bytes are not a
    /// well-formed v1 sketch.
    pub fn from_text(text: &str) -> Result<EulerSketch, Error> {
        EulerSketch::decode(&text::decode(text)?)
    }
}

impl Default for EulerSketch {
    /// An empty sketch at the default scaling factor, m = 16 (about 1%).
    fn default() -> EulerSketch {
        EulerSketch::new(Self::DEFAULT_SCALING_FACTOR).expect("the default factor is valid")
    }
}

/// Two sketches are equal when they have the same scaling factor and the same counts, which is
/// exactly when they encode to the same bytes.
impl PartialEq for EulerSketch {
    fn eq(&self, other: &EulerSketch) -> bool {
        self.m == other.m
            && self.total == other.total
            && self.zero_count == other.zero_count
            && self.positive == other.positive
            && self.negative == other.negative
    }
}

impl Eq for EulerSketch {}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(bytes: &[u8]) -> String {
        bytes
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<Vec<_>>()
            .join(" ")
    }

    /// The ten values of the worked example in docs/SPEC.md.
    fn worked_example() -> EulerSketch {
        let mut sketch = EulerSketch::new(16).unwrap();
        for value in [1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5] {
            sketch.add(value).unwrap();
        }
        sketch
    }

    #[test]
    fn spec_worked_example() {
        let sketch = worked_example();
        assert_eq!(
            hex(&sketch.encode()),
            "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00"
        );
        assert_eq!(sketch.to_text(), "ASoQAQQABQB8AgcBKAA=");
        assert_eq!(sketch.count(), 10);
        assert_eq!(sketch.accuracy_level(), Some(5));
        assert_eq!(sketch.relative_accuracy().to_bits(), 0x3f84_7ab4_8ae4_5954);
        let median = sketch.quantile(0.5).unwrap().unwrap();
        assert_eq!(median.to_bits(), 0x3ff0_28f5_6915_c8b3);
        assert_eq!(EulerSketch::decode(&sketch.encode()).unwrap(), sketch);
        assert_eq!(
            EulerSketch::from_text(" ASoQ AQQA BQB8 AgcB KAA= \n").unwrap(),
            sketch
        );
    }

    #[test]
    fn index_range_at_m16() {
        let sketch = EulerSketch::new(16).unwrap();
        assert_eq!(sketch.min_index(), -35_420);
        assert_eq!(sketch.max_index(), 35_489);
    }

    #[test]
    fn skips_and_zeroes() {
        let mut sketch = EulerSketch::default();
        for value in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
            sketch.add(value).unwrap();
        }
        sketch.add_n(1.0, 0).unwrap();
        sketch.add_decimal(1, -400).unwrap(); // too large for a double: skipped
        sketch.add_decimal_str("1e400").unwrap();
        assert!(sketch.is_empty());
        assert_eq!(sketch.quantile(0.5), Ok(None));
        assert_eq!(hex(&sketch.encode()), "01 00 10");

        for value in [0.0, -0.0, 5e-324, -2.2250738585072014e-308] {
            sketch.add(value).unwrap();
        }
        sketch.add_decimal(1, 400).unwrap(); // rounds to zero: counted as zero
        assert_eq!(sketch.count(), 5);
        assert_eq!(hex(&sketch.encode()), "01 20 10 05");
        assert_eq!(sketch.quantile(1.0), Ok(Some(0.0)));
        assert_eq!(sketch.add_decimal_str("twelve"), Err(Error::InvalidDecimal));
    }

    #[test]
    fn typed_adds_match_their_doubles() {
        let mut typed = EulerSketch::default();
        typed.add_i64(42).unwrap();
        typed.add_i64(-7).unwrap();
        typed.add_decimal(1999, 2).unwrap();
        typed.add_decimal_str("19.99").unwrap();
        let mut plain = EulerSketch::default();
        for value in [42.0, -7.0, 19.99, 19.99] {
            plain.add(value).unwrap();
        }
        assert_eq!(typed, plain);
    }

    #[test]
    fn invalid_arguments() {
        assert_eq!(
            EulerSketch::new(0).unwrap_err(),
            Error::InvalidScalingFactor(0)
        );
        assert_eq!(
            EulerSketch::new(32_769).unwrap_err(),
            Error::InvalidScalingFactor(32_769)
        );
        assert!(EulerSketch::new(32_768).is_ok());
        for a in [f64::NAN, 0.0, -0.1, 1.0, 1.5, 1e-9] {
            assert!(matches!(
                EulerSketch::for_accuracy(a),
                Err(Error::InvalidAccuracy(_))
            ));
        }
        assert_eq!(EulerSketch::scaling_factor_for(0.01), Ok(16));
        assert_eq!(EulerSketch::scaling_factor_for(0.5), Ok(1));

        // An invalid q is an error even on an empty sketch; −0 counts as 0.
        let empty = EulerSketch::default();
        for q in [f64::NAN, -0.1, 1.0000000000000002, f64::INFINITY] {
            assert!(matches!(empty.quantile(q), Err(Error::InvalidQuantile(_))));
            assert!(matches!(
                empty.quantiles(&[0.5, q]),
                Err(Error::InvalidQuantile(_))
            ));
        }
        assert_eq!(empty.quantile(-0.0), Ok(None));
        assert_eq!(empty.quantiles(&[0.0, 1.0]), Ok(vec![None, None]));
    }

    #[test]
    fn merge_folds_to_the_coarser_factor() {
        let values = [1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5];
        let coarse = worked_example();
        let mut fine = EulerSketch::new(32).unwrap();
        for value in values {
            fine.add(value).unwrap();
        }
        let expected = "01 32 10 02 04 00 05 00 7c 03 5f 02 01 28 02 02";

        let mut into_coarse = coarse.clone();
        into_coarse.merge(&fine).unwrap();
        assert_eq!(hex(&into_coarse.encode()), expected);

        let mut into_fine = fine.clone();
        into_fine.merge(&coarse).unwrap();
        assert_eq!(into_fine.scaling_factor(), 16);
        assert_eq!(hex(&into_fine.encode()), expected);
        assert_eq!(into_fine, into_coarse);
    }

    #[test]
    fn a_failed_merge_changes_nothing() {
        let mut a = EulerSketch::new(16).unwrap();
        a.add_n(1.0, 5).unwrap();
        a.add_n(3.0, MAX_BUCKET_COUNT).unwrap();
        let before = a.clone();

        let mut off_ladder = EulerSketch::new(24).unwrap();
        off_ladder.add(1.0).unwrap();
        assert_eq!(
            a.merge(&off_ladder),
            Err(Error::IncompatibleFactors(16, 24))
        );
        assert_eq!(a, before);

        // The bucket of 1.0 has room, the bucket of 3.0 does not: nothing may be added.
        let mut b = EulerSketch::new(16).unwrap();
        b.add(1.0).unwrap();
        b.add(3.0).unwrap();
        assert_eq!(a.merge(&b), Err(Error::CountLimit));
        assert_eq!(a, before);

        // The same when this sketch is the finer one and has to fold first.
        let mut fine = EulerSketch::new(32).unwrap();
        fine.add(1.0).unwrap();
        fine.add(3.0).unwrap();
        let fine_before = fine.clone();
        assert_eq!(fine.merge(&a), Err(Error::CountLimit));
        assert_eq!(fine, fine_before);
        assert_eq!(fine.scaling_factor(), 32);

        assert_eq!(a.add(3.0), Err(Error::CountLimit));
        assert_eq!(a, before);
    }

    #[test]
    fn both_walks_select_the_same_bucket() {
        let mut state: u64 = 0x2545_F491_4F6C_DD1D;
        let mut next = || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state
        };
        for round in 0..300 {
            let mut sketch = EulerSketch::new(1 << (round % 8)).unwrap();
            let buckets = 1 + next() % 12;
            for _ in 0..buckets {
                let value = match next() % 5 {
                    0 => 0.0,
                    1 | 2 => -((next() % 1000) as f64) / 7.0,
                    _ => (next() % 1000) as f64 / 7.0,
                };
                // Counts up to 2^55 put some totals above 2^53, where doubles lose whole numbers.
                let count = 1 + (next() >> (9 + next() % 55));
                sketch.add_n(value, count).unwrap();
            }
            let top = (sketch.count() - 1) as f64;
            for step in 0..=200 {
                let rank = match step {
                    0 => 0.0,
                    1 => top,
                    _ => (next() >> 11) as f64 / (1u64 << 53) as f64 * top,
                };
                assert_eq!(
                    sketch.walk_up(rank).to_bits(),
                    sketch.walk_down(rank).to_bits(),
                    "round {round}, rank {rank}"
                );
            }
        }
    }
}
