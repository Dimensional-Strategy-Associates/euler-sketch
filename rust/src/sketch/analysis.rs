//! Bounds, sums, subtraction and the two-sample tests: the sections "Bounds, sums and
//! subtraction" and "Two-sample tests" of docs/SPEC.md.
//!
//! Every result is formed exactly in whole numbers and rounded once to a double. A bound is
//! rounded outward: a lower bound toward minus infinity, an upper bound toward plus infinity.

use super::EulerSketch;
use crate::error::Error;
use crate::exact::{ratio, Natural, Rounding, DOUBLE_SCALE};
use crate::fdlibm;
use crate::store::Store;

/// The margin by which a bucket's computed edges are moved outward: 2^−36.
const BOUND_MARGIN: f64 = 1.0 / (1u64 << 36) as f64;

/// The certain range that holds the rank of a value: the fraction of a sketch's values at or
/// below it. Both bounds are from 0 to 1. See [`EulerSketch::rank_bounds`].
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct RankBounds {
    /// The rank is at least this.
    pub lower: f64,
    /// The rank is at most this.
    pub upper: f64,
}

/// The certain range that holds a count of values, as exact whole numbers. See
/// [`EulerSketch::count_between_bounds`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CountBounds {
    /// The count is at least this.
    pub lower: u64,
    /// The count is at most this.
    pub upper: u64,
}

/// A quantile with the bounds on its value and on its rank. Every bound is certain. See
/// [`EulerSketch::quantile_with_bounds`].
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct QuantileWithBounds {
    /// The quantile, identical to [`EulerSketch::quantile`].
    pub value: f64,
    /// Every value counted in the selected bucket is at least this.
    pub value_lower: f64,
    /// Every value counted in the selected bucket is at most this.
    pub value_upper: f64,
    /// The fraction of values before the selected bucket.
    pub rank_lower: f64,
    /// The fraction of values before or in the selected bucket.
    pub rank_upper: f64,
}

/// An estimate with a lower and an upper bound that always contain the true number. See
/// [`EulerSketch::sum_with_bounds`] and [`EulerSketch::mean_with_bounds`].
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ValueWithBounds {
    /// The estimate.
    pub value: f64,
    /// The true number is at least this.
    pub lower: f64,
    /// The true number is at most this.
    pub upper: f64,
}

/// The result of a Mann-Whitney test of sketch A against sketch B. See
/// [`EulerSketch::mann_whitney`].
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct MannWhitney {
    /// The share of pairs, one value from each sketch, in which A's value is the larger, with a
    /// tie counted as half.
    pub probability: f64,
    /// The share if every tied pair went B's way.
    pub probability_lower: f64,
    /// The share if every tied pair went A's way.
    pub probability_upper: f64,
    /// The two-sided p-value, or `None` when every value of both sketches is in one bucket.
    pub p_value: Option<f64>,
}

/// The result of a threshold test of sketch A against sketch B. See
/// [`EulerSketch::threshold_test`].
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ThresholdTest {
    /// The share of A's values above the split.
    pub share_a: f64,
    /// The share of B's values above the split.
    pub share_b: f64,
    /// The two-sided p-value, or `None` when every value of both sketches is on one side of the
    /// split.
    pub p_value: Option<f64>,
}

/// Where a value sits on the quantile walk. The order of the variants, and of the keys inside
/// them, is the order of the walk.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Position {
    /// −∞: before every bucket.
    BeforeAll,
    /// A bucket of the negative store, keyed by its index negated: the walk runs from the
    /// highest index down.
    Negative(i64),
    /// The zero count.
    Zero,
    /// A bucket of the positive store, by its index.
    Positive(i64),
    /// +∞: after every bucket.
    AfterAll,
}

/// Which number of each bucket a sum uses.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Part {
    Estimate,
    Lower,
    Upper,
}

fn rank_bounds_of(before: u64, at: u64, total: u64) -> RankBounds {
    let n = Natural::from_u64(total);
    RankBounds {
        lower: ratio(false, &Natural::from_u64(before), &n, 0, Rounding::Down),
        upper: ratio(
            false,
            &Natural::from_u128(before as u128 + at as u128),
            &n,
            0,
            Rounding::Up,
        ),
    }
}

/// A new store holding a's counts minus b's, without the buckets that reach 0.
fn difference(a: &Store, b: &Store) -> Result<Store, Error> {
    if b.iter().any(|(key, count)| count > a.get(key)) {
        return Err(Error::NegativeCount);
    }
    let mut out = Store::new();
    for (key, count) in a.iter() {
        let left = count - b.get(key);
        if left > 0 {
            out.add(key, left)?;
        }
    }
    Ok(out)
}

/// p = erfc(sqrt(z² / 2)), with z² the exact ratio rounded once to the nearest double.
fn p_value(numerator: &Natural, denominator: &Natural) -> f64 {
    let z_squared = ratio(false, numerator, denominator, 0, Rounding::Nearest);
    let h = z_squared / 2.0;
    let x = h.sqrt();
    fdlibm::erfc(x)
}

impl EulerSketch {
    /// The position of a value on the walk. `x` must not be NaN.
    fn position(&self, x: f64) -> Position {
        if x == f64::NEG_INFINITY {
            Position::BeforeAll
        } else if x == f64::INFINITY {
            Position::AfterAll
        } else if x.abs() <= self.zero_threshold {
            Position::Zero
        } else if x > 0.0 {
            Position::Positive(self.index(x.abs()) as i64)
        } else {
            Position::Negative(-(self.index(x.abs()) as i64))
        }
    }

    /// B: the total of all counts before a position on the walk.
    fn count_before(&self, position: Position) -> u64 {
        match position {
            Position::BeforeAll => 0,
            Position::AfterAll => self.total,
            Position::Negative(key) => self
                .negative
                .iter()
                .filter(|&(index, _)| -(index as i64) < key)
                .map(|(_, count)| count)
                .sum(),
            Position::Zero => self.negative.iter().map(|(_, count)| count).sum(),
            Position::Positive(key) => {
                let negative: u64 = self.negative.iter().map(|(_, count)| count).sum();
                let below: u64 = self
                    .positive
                    .iter()
                    .filter(|&(index, _)| (index as i64) < key)
                    .map(|(_, count)| count)
                    .sum();
                negative + self.zero_count + below
            }
        }
    }

    /// c: the count at a position on the walk.
    fn count_at(&self, position: Position) -> u64 {
        match position {
            Position::Negative(key) => self.negative.get(-key as i32),
            Position::Zero => self.zero_count,
            Position::Positive(key) => self.positive.get(key as i32),
            Position::BeforeAll | Position::AfterAll => 0,
        }
    }

    /// The certain range that holds the rank of `value`: the fraction of this sketch's values
    /// at or below it. `None` for a sketch with no values. −∞ gives 0 and 0, and +∞ gives 1
    /// and 1.
    ///
    /// The bounds are certain, but nothing is promised about how far apart they are: the gap is
    /// the share of all values that fell in the value's own bucket.
    ///
    /// Fails if `value` is NaN, even for an empty sketch.
    pub fn rank_bounds(&self, value: f64) -> Result<Option<RankBounds>, Error> {
        if value.is_nan() {
            return Err(Error::InvalidValue);
        }
        if self.total == 0 {
            return Ok(None);
        }
        let position = self.position(value);
        Ok(Some(rank_bounds_of(
            self.count_before(position),
            self.count_at(position),
            self.total,
        )))
    }

    /// The certain range that holds the number of values v with `low < v <= high`. −∞ and +∞
    /// mean no limit on that side. An empty sketch gives 0 and 0.
    ///
    /// Fails if a threshold is NaN or `low` is above `high`.
    pub fn count_between_bounds(&self, low: f64, high: f64) -> Result<CountBounds, Error> {
        if low.is_nan() || high.is_nan() {
            return Err(Error::InvalidValue);
        }
        if low > high {
            return Err(Error::InvalidRange(low, high));
        }
        if low == high {
            return Ok(CountBounds { lower: 0, upper: 0 });
        }
        let low = self.position(low);
        let high = self.position(high);
        let at_low = self.count_at(low);
        if low == high {
            return Ok(CountBounds {
                lower: 0,
                upper: at_low,
            });
        }
        let between = self.count_before(high) - self.count_before(low) - at_low;
        Ok(CountBounds {
            lower: between,
            upper: between + at_low + self.count_at(high),
        })
    }

    /// The lower value bound of positive bucket i: exp(i / s) × (1 − 2^−36).
    fn lower_edge(&self, index: i32) -> f64 {
        fdlibm::exp(index as f64 / self.s) * (1.0 - BOUND_MARGIN)
    }

    /// The upper value bound of positive bucket i: exp((i + 1) / s) × (1 + 2^−36), or the
    /// largest finite double when that is infinite.
    fn upper_edge(&self, index: i32) -> f64 {
        let v = fdlibm::exp((index + 1) as f64 / self.s) * (1.0 + BOUND_MARGIN);
        if v.is_infinite() {
            f64::MAX
        } else {
            v
        }
    }

    /// The value at quantile q with the bounds on that value and on its rank, or `None` for a
    /// sketch with no values. The value is exactly what [`EulerSketch::quantile`] returns.
    ///
    /// Fails if q is NaN or outside 0 to 1, even for an empty sketch.
    pub fn quantile_with_bounds(&self, q: f64) -> Result<Option<QuantileWithBounds>, Error> {
        if !(0.0..=1.0).contains(&q) {
            return Err(Error::InvalidQuantile(q));
        }
        if self.total == 0 {
            return Ok(None);
        }
        let rank = q * (self.total - 1) as f64;

        // The spec's walk, keeping the selected bucket: the first whose running total, as a
        // double, exceeds the rank, or the last bucket of the walk if none does.
        let mut selected = (Position::BeforeAll, 0u64, 0u64); // position, before, at
        let mut running: u64 = 0;
        let mut found = false;
        for &key in self.negative.sorted_keys().iter().rev() {
            let at = self.negative.get(key);
            selected = (Position::Negative(-(key as i64)), running, at);
            running += at;
            if running as f64 > rank {
                found = true;
                break;
            }
        }
        if !found && self.zero_count > 0 {
            selected = (Position::Zero, running, self.zero_count);
            running += self.zero_count;
            found = running as f64 > rank;
        }
        if !found {
            for &key in self.positive.sorted_keys() {
                let at = self.positive.get(key);
                selected = (Position::Positive(key as i64), running, at);
                running += at;
                if running as f64 > rank {
                    break;
                }
            }
        }

        let (position, before, at) = selected;
        let (value, value_lower, value_upper) = match position {
            Position::Positive(key) => {
                let index = key as i32;
                (
                    self.value(index),
                    self.lower_edge(index),
                    self.upper_edge(index),
                )
            }
            Position::Negative(key) => {
                let index = -key as i32;
                (
                    -self.value(index),
                    -self.upper_edge(index),
                    -self.lower_edge(index),
                )
            }
            _ => (0.0, -self.zero_threshold, self.zero_threshold),
        };
        let ranks = rank_bounds_of(before, at, self.total);
        Ok(Some(QuantileWithBounds {
            value,
            value_lower,
            value_upper,
            rank_lower: ranks.lower,
            rank_upper: ranks.upper,
        }))
    }

    /// The exact sum of count × value over every bucket, as a sign and a whole number of units
    /// of 2^−1074. `part` picks v̂, the lower value bounds or the upper value bounds; the zero
    /// count adds nothing to the estimate, and −t or t per value to the bounds.
    fn exact_sum(&self, part: Part) -> (bool, Natural) {
        let mut plus = Natural::zero();
        let mut minus = Natural::zero();
        for (key, count) in self.positive.iter() {
            let v = match part {
                Part::Estimate => self.value(key),
                Part::Lower => self.lower_edge(key),
                Part::Upper => self.upper_edge(key),
            };
            plus = plus.add(&Natural::scaled(v).mul_u64(count));
        }
        for (key, count) in self.negative.iter() {
            let v = match part {
                Part::Estimate => self.value(key),
                Part::Lower => self.upper_edge(key),
                Part::Upper => self.lower_edge(key),
            };
            minus = minus.add(&Natural::scaled(v).mul_u64(count));
        }
        if self.zero_count > 0 {
            let zeros = Natural::scaled(self.zero_threshold).mul_u64(self.zero_count);
            match part {
                Part::Estimate => {}
                Part::Lower => minus = minus.add(&zeros),
                Part::Upper => plus = plus.add(&zeros),
            }
        }
        let (magnitude, negative) = plus.abs_diff(&minus);
        (negative, magnitude)
    }

    fn rounded_sum(&self, part: Part, divisor: &Natural, rounding: Rounding) -> f64 {
        let (negative, magnitude) = self.exact_sum(part);
        ratio(negative, &magnitude, divisor, DOUBLE_SCALE, rounding)
    }

    /// The estimated sum of the values, or `None` for a sketch with no values: the exact sum of
    /// every bucket's count times the value reported for that bucket, rounded once to the
    /// nearest double. It is an estimate within the sketch's relative accuracy for values of
    /// one sign, not an exact total.
    ///
    /// Fails with [`Error::SumTooLarge`] if the sum is too large for a double.
    pub fn sum(&self) -> Result<Option<f64>, Error> {
        if self.total == 0 {
            return Ok(None);
        }
        let sum = self.rounded_sum(Part::Estimate, &Natural::from_u64(1), Rounding::Nearest);
        if sum.is_infinite() {
            return Err(Error::SumTooLarge);
        }
        Ok(Some(sum))
    }

    /// The estimated mean of the values, or `None` for a sketch with no values: the exact sum
    /// of [`EulerSketch::sum`] divided by the count, rounded once to the nearest double. It
    /// never overflows.
    pub fn mean(&self) -> Option<f64> {
        if self.total == 0 {
            return None;
        }
        let n = Natural::from_u64(self.total);
        Some(self.rounded_sum(Part::Estimate, &n, Rounding::Nearest))
    }

    fn value_with_bounds(&self, divisor: &Natural) -> ValueWithBounds {
        ValueWithBounds {
            value: self.rounded_sum(Part::Estimate, divisor, Rounding::Nearest),
            lower: self.rounded_sum(Part::Lower, divisor, Rounding::Down),
            upper: self.rounded_sum(Part::Upper, divisor, Rounding::Up),
        }
    }

    /// The estimated sum with a lower and an upper bound that always contain the true sum, or
    /// `None` for a sketch with no values.
    ///
    /// Fails with [`Error::SumTooLarge`] if the sum or a bound is too large for a double.
    pub fn sum_with_bounds(&self) -> Result<Option<ValueWithBounds>, Error> {
        if self.total == 0 {
            return Ok(None);
        }
        let result = self.value_with_bounds(&Natural::from_u64(1));
        if result.value.is_infinite() || result.lower.is_infinite() || result.upper.is_infinite() {
            return Err(Error::SumTooLarge);
        }
        Ok(Some(result))
    }

    /// The estimated mean with a lower and an upper bound that always contain the true mean, or
    /// `None` for a sketch with no values.
    pub fn mean_with_bounds(&self) -> Option<ValueWithBounds> {
        if self.total == 0 {
            return None;
        }
        Some(self.value_with_bounds(&Natural::from_u64(self.total)))
    }

    /// Removes `other`'s counts from this sketch: the inverse of [`EulerSketch::merge`]. One
    /// scaling factor must be a whole multiple of the other; the result keeps the coarser
    /// (smaller) factor, so this sketch's factor drops when `other` is coarser. `other` is not
    /// modified.
    ///
    /// The sketch holds counts, not values, so this cannot tell whether `other` was ever merged
    /// in: it succeeds whenever every count is large enough.
    ///
    /// Fails, leaving this sketch unchanged, if neither factor divides the other
    /// ([`Error::IncompatibleFactors`]), if folding the finer sketch would take a count to 2^56
    /// ([`Error::CountLimit`]) or if a count would go below zero ([`Error::NegativeCount`]).
    pub fn subtract(&mut self, other: &EulerSketch) -> Result<(), Error> {
        if self.m % other.m != 0 && other.m % self.m != 0 {
            return Err(Error::IncompatibleFactors(self.m, other.m));
        }
        let target = self.m.min(other.m);
        // Both folds come before any count is compared, so a fold that fails is reported first.
        let folded_self;
        let (self_positive, self_negative) = if self.m > target {
            let k = self.m / target;
            folded_self = (self.positive.folded(k)?, self.negative.folded(k)?);
            (&folded_self.0, &folded_self.1)
        } else {
            (&self.positive, &self.negative)
        };
        let folded_other;
        let (other_positive, other_negative) = if other.m > target {
            let k = other.m / target;
            folded_other = (other.positive.folded(k)?, other.negative.folded(k)?);
            (&folded_other.0, &folded_other.1)
        } else {
            (&other.positive, &other.negative)
        };
        if other.zero_count > self.zero_count {
            return Err(Error::NegativeCount);
        }
        let positive = difference(self_positive, other_positive)?;
        let negative = difference(self_negative, other_negative)?;
        self.positive = positive;
        self.negative = negative;
        self.zero_count -= other.zero_count;
        self.total -= other.total;
        if self.m > target {
            self.set_scaling_factor(target);
        }
        Ok(())
    }

    /// The coarser of two factors that divide one another.
    fn common_factor(&self, other: &EulerSketch) -> Result<u32, Error> {
        if self.m % other.m != 0 && other.m % self.m != 0 {
            return Err(Error::IncompatibleFactors(self.m, other.m));
        }
        Ok(self.m.min(other.m))
    }

    /// This sketch folded to a coarser factor that divides its own.
    fn folded_to(&self, target: u32) -> Result<EulerSketch, Error> {
        let mut out = EulerSketch::new(target)?;
        let k = self.m / target;
        out.positive = self.positive.folded(k)?;
        out.negative = self.negative.folded(k)?;
        out.zero_count = self.zero_count;
        out.total = self.total;
        Ok(out)
    }

    /// The counts in the quantile walk's order, each with its position.
    fn walk(&self) -> Vec<(Position, u64)> {
        let mut out = Vec::with_capacity(self.negative.sorted_keys().len() + 1);
        for &key in self.negative.sorted_keys().iter().rev() {
            out.push((Position::Negative(-(key as i64)), self.negative.get(key)));
        }
        if self.zero_count > 0 {
            out.push((Position::Zero, self.zero_count));
        }
        for &key in self.positive.sorted_keys() {
            out.push((Position::Positive(key as i64), self.positive.get(key)));
        }
        out
    }

    /// The Mann-Whitney test of this sketch, A, against `other`, B: whether A's values tend to
    /// be larger. A pair of values in one bucket counts as a tie. `None` if either sketch has
    /// no values. The finer sketch is folded to the coarser factor first; neither is modified.
    ///
    /// Fails with [`Error::IncompatibleFactors`] if neither scaling factor divides the other.
    pub fn mann_whitney(&self, other: &EulerSketch) -> Result<Option<MannWhitney>, Error> {
        let target = self.common_factor(other)?;
        if self.total == 0 || other.total == 0 {
            return Ok(None);
        }
        let folded_a;
        let a = if self.m == target {
            self
        } else {
            folded_a = self.folded_to(target)?;
            &folded_a
        };
        let folded_b;
        let b = if other.m == target {
            other
        } else {
            folded_b = other.folded_to(target)?;
            &folded_b
        };
        let walk_a = a.walk();
        let walk_b = b.walk();

        let mut u_low = Natural::zero(); // Σ a × cumB
        let mut ties = Natural::zero(); // T = Σ a × b
        let mut e = Natural::zero(); // E = Σ ((a + b)^3 − (a + b))
        let mut cum_b = Natural::zero();
        let (mut i, mut j) = (0, 0);
        while i < walk_a.len() || j < walk_b.len() {
            let position = if j >= walk_b.len() || (i < walk_a.len() && walk_a[i].0 <= walk_b[j].0)
            {
                walk_a[i].0
            } else {
                walk_b[j].0
            };
            let mut count_a = 0u64;
            let mut count_b = 0u64;
            if i < walk_a.len() && walk_a[i].0 == position {
                count_a = walk_a[i].1;
                i += 1;
            }
            if j < walk_b.len() && walk_b[j].0 == position {
                count_b = walk_b[j].1;
                j += 1;
            }
            u_low = u_low.add(&cum_b.mul_u64(count_a));
            ties = ties.add(&Natural::from_u128(count_a as u128 * count_b as u128));
            let both = Natural::from_u128(count_a as u128 + count_b as u128);
            e = e.add(&both.mul(&both).mul(&both).sub(&both));
            cum_b = cum_b.add(&Natural::from_u64(count_b));
        }

        let n_a = Natural::from_u64(a.total);
        let n_b = Natural::from_u64(b.total);
        let n = n_a.add(&n_b);
        let pairs = n_a.mul(&n_b);
        let twice = u_low.shl(1).add(&ties); // 2 U_low + T
        let probability = ratio(false, &twice, &pairs.shl(1), 0, Rounding::Nearest);
        let probability_lower = ratio(false, &u_low, &pairs, 0, Rounding::Down);
        let probability_upper = ratio(false, &u_low.add(&ties), &pairs, 0, Rounding::Up);

        let spread = n.mul(&n).mul(&n).sub(&n).sub(&e); // N^3 − N − E
        let p_value = if spread.is_zero() {
            None
        } else {
            let (centered, _) = twice.abs_diff(&pairs);
            let numerator = centered
                .mul(&centered)
                .mul_u64(3)
                .mul(&n)
                .mul(&n.sub(&Natural::from_u64(1)));
            Some(p_value(&numerator, &pairs.mul(&spread)))
        };
        Ok(Some(MannWhitney {
            probability,
            probability_lower,
            probability_upper,
            p_value,
        }))
    }

    /// The threshold test of this sketch, A, against `other`, B: whether the share of values
    /// above `threshold` differs. The split is at the top of the threshold's bucket, so values
    /// in the threshold's own bucket count as not above. `None` if either sketch has no values.
    /// The finer sketch is folded to the coarser factor first; neither is modified.
    ///
    /// Fails with [`Error::IncompatibleFactors`] if neither scaling factor divides the other,
    /// and with [`Error::InvalidValue`] if `threshold` is NaN.
    pub fn threshold_test(
        &self,
        other: &EulerSketch,
        threshold: f64,
    ) -> Result<Option<ThresholdTest>, Error> {
        let target = self.common_factor(other)?;
        if threshold.is_nan() {
            return Err(Error::InvalidValue);
        }
        if self.total == 0 || other.total == 0 {
            return Ok(None);
        }
        let folded_a;
        let a = if self.m == target {
            self
        } else {
            folded_a = self.folded_to(target)?;
            &folded_a
        };
        let folded_b;
        let b = if other.m == target {
            other
        } else {
            folded_b = other.folded_to(target)?;
            &folded_b
        };
        let position = a.position(threshold);
        let above_a = a.total - a.count_before(position) - a.count_at(position);
        let above_b = b.total - b.count_before(position) - b.count_at(position);
        let n_a = Natural::from_u64(a.total);
        let n_b = Natural::from_u64(b.total);
        let k_a = Natural::from_u64(above_a);
        let k_b = Natural::from_u64(above_b);
        let n = n_a.add(&n_b);
        let k = k_a.add(&k_b);
        let share_a = ratio(false, &k_a, &n_a, 0, Rounding::Nearest);
        let share_b = ratio(false, &k_b, &n_b, 0, Rounding::Nearest);

        let p_value = if k.is_zero() || k == n {
            None
        } else {
            let (cross, _) = k_a.mul(&n_b).abs_diff(&k_b.mul(&n_a));
            let numerator = n.mul(&cross.mul(&cross));
            let denominator = n_a.mul(&n_b).mul(&k).mul(&n.sub(&k));
            Some(p_value(&numerator, &denominator))
        };
        Ok(Some(ThresholdTest {
            share_a,
            share_b,
            p_value,
        }))
    }
}
