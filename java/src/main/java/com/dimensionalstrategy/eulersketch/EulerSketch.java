package com.dimensionalstrategy.eulersketch;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * EulerSketch v1: a relative-error quantile sketch with exact merges and one canonical byte
 * format. This is the general class, which accepts any whole scaling factor m from 1 to 32,768;
 * {@link LadderEulerSketch} is the class most users want, and takes an accuracy level instead.
 *
 * <p>Three terms describe one thing, a sketch's maximum relative error (see "Accuracy
 * vocabulary" in docs/SPEC.md). The <em>scaling factor</em> m is what the bytes store and what
 * this class takes. The <em>accuracy</em> α is the error itself as a number, such as 0.01. The
 * <em>accuracy level</em> is a whole number from 1 to 16 that names the ladder of factors that
 * are powers of two: level L means m = 2^(L − 1), and level 5 is m = 16, about 1%.
 *
 * <p>The arithmetic in this class follows the "Exact steps (normative)" of docs/SPEC.md and must
 * not be rearranged: every implementation has to agree bit for bit. {@code StrictMath.log} and
 * {@code StrictMath.exp} are fdlibm's; {@code Math.log}, {@code Math.exp}, {@code Math.pow} and
 * {@code Math.fma} must never be used here.
 *
 * <p>Instances are mutable and not thread-safe.
 */
public class EulerSketch {
  public static final int MIN_SCALING_FACTOR = 1;
  public static final int MAX_SCALING_FACTOR = 32_768;
  /** m = 16, about 1% relative accuracy. */
  public static final int DEFAULT_SCALING_FACTOR = 16;

  /** The largest count a single bucket, or the zero count, may hold: 2^56 − 1. */
  static final long MAX_BUCKET_COUNT = (1L << 56) - 1;

  /** The smallest normal double, 2^−1022. */
  private static final double MIN_NORMAL = 2.2250738585072014e-308;

  private int m;
  private double s;
  private double gamma;
  private double zeroThreshold;
  private double c;
  private int minIndex;
  private int maxIndex;

  // Package-private so the codec can read and fill them.
  long zeroCount;
  Store positive = new Store();
  Store negative = new Store();
  long total;

  /** Creates an empty sketch at the default scaling factor, m = 16 (about 1%). */
  public EulerSketch() {
    this(DEFAULT_SCALING_FACTOR);
  }

  /**
   * Creates an empty sketch.
   *
   * @param scalingFactor the whole-number scaling factor m, from 1 to 32,768
   */
  public EulerSketch(int scalingFactor) {
    setScalingFactor(scalingFactor);
  }

  /** Creates an empty sketch with the smallest m that is at least as accurate as requested. */
  public static EulerSketch forAccuracy(double relativeAccuracy) {
    return new EulerSketch(scalingFactorFor(relativeAccuracy));
  }

  /**
   * The smallest scaling factor m from 1 to 32,768 whose own accuracy α(m) is at most
   * {@code relativeAccuracy}, so the accuracy a sketch reports maps back to its own factor.
   *
   * @throws IllegalArgumentException if α is NaN, 0 or less, or 1 or more, or below α(32,768);
   *     the request is never clamped
   */
  public static int scalingFactorFor(double relativeAccuracy) {
    double a = relativeAccuracy;
    if (!(a > 0.0 && a < 1.0)) {
      throw new IllegalArgumentException(
          "relative accuracy must be strictly between 0 and 1, got " + a);
    }
    if (!(accuracyOf(MAX_SCALING_FACTOR) <= a)) {
      throw new IllegalArgumentException(
          "relative accuracy " + a + " needs a scaling factor above " + MAX_SCALING_FACTOR);
    }
    // α(m) falls strictly as m grows, so binary search finds the smallest m with α(m) <= a.
    int lo = MIN_SCALING_FACTOR; // the answer is in lo..hi
    int hi = MAX_SCALING_FACTOR;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (accuracyOf(mid) <= a) {
        hi = mid;
      } else {
        lo = mid + 1;
      }
    }
    return lo;
  }

  /** α(m): the accuracy a sketch with scaling factor m reports, by the spec's exact steps. */
  static double accuracyOf(int scalingFactor) {
    double gamma = StrictMath.exp(1.0 / (scalingFactor * 3.125));
    return (gamma - 1.0) / (gamma + 1.0);
  }

  private void setScalingFactor(int scalingFactor) {
    if (scalingFactor < MIN_SCALING_FACTOR || scalingFactor > MAX_SCALING_FACTOR) {
      throw new IllegalArgumentException(
          "scaling factor must be from 1 to 32768, got " + scalingFactor);
    }
    m = scalingFactor;
    s = m * 3.125;
    gamma = StrictMath.exp(1.0 / s);
    zeroThreshold = gamma * MIN_NORMAL;
    c = (2.0 * gamma) / (gamma + 1.0);
    minIndex = (int) Math.floor(StrictMath.log(MIN_NORMAL) * s);
    maxIndex = (int) Math.floor(StrictMath.log(Double.MAX_VALUE) * s);
  }

  /** lo: the lowest valid bucket index for this m, floor(log(smallest normal double) × s). */
  int minIndex() {
    return minIndex;
  }

  /** hi: the highest valid bucket index for this m, floor(log(largest finite double) × s). */
  int maxIndex() {
    return maxIndex;
  }

  /** The scaling factor m. A merge with a coarser sketch lowers it. */
  public int scalingFactor() {
    return m;
  }

  /** The relative accuracy α = (γ − 1) / (γ + 1). */
  public double relativeAccuracy() {
    return (gamma - 1.0) / (gamma + 1.0);
  }

  /**
   * The accuracy level, 1 to 16, when the scaling factor is on the ladder (a power of two):
   * level L means m = 2^(L − 1). Empty for any other factor, which has no level. A
   * {@link LadderEulerSketch} always has one.
   */
  public OptionalInt accuracyLevel() {
    return Integer.bitCount(m) == 1
        ? OptionalInt.of(Integer.numberOfTrailingZeros(m) + 1)
        : OptionalInt.empty();
  }

  /** The total number of values counted. */
  public long count() {
    return total;
  }

  public boolean isEmpty() {
    return total == 0;
  }

  /**
   * The number of non-empty buckets, positive and negative together. The zero count is not a
   * bucket. This is what a sketch's size in memory and in bytes grows with.
   */
  public int bucketCount() {
    return positive.size() + negative.size();
  }

  /** The bucket index of a magnitude above the zero threshold: floor(log(|v|) × s). */
  int index(double magnitude) {
    return (int) Math.floor(StrictMath.log(magnitude) * s);
  }

  /**
   * The value reported for bucket i: exp(i / s) × c, or the largest finite double when that
   * product overflows to infinity in the highest buckets.
   */
  double value(int index) {
    double v = StrictMath.exp((double) index / s) * c;
    return Double.isInfinite(v) ? Double.MAX_VALUE : v;
  }

  /** Adds one value. NaN and infinities are skipped. */
  public void add(double value) {
    add(value, 1L);
  }

  /**
   * Adds a value {@code count} times. NaN and infinities are skipped.
   *
   * @throws IllegalArgumentException if count is not positive
   * @throws ArithmeticException if a bucket would reach 2^56 or the total would exceed 2^63 − 1;
   *     the sketch is left unchanged
   */
  public void add(double value, long count) {
    if (count <= 0) {
      throw new IllegalArgumentException("count must be positive, got " + count);
    }
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      return;
    }
    if (count > Long.MAX_VALUE - total) {
      throw new ArithmeticException("total count would exceed 2^63 - 1");
    }
    double magnitude = Math.abs(value);
    if (magnitude <= zeroThreshold) {
      if (count > MAX_BUCKET_COUNT - zeroCount) {
        throw new ArithmeticException("zero count would reach 2^56");
      }
      zeroCount += count;
    } else if (value > 0.0) {
      positive.add(index(magnitude), count);
    } else {
      negative.add(index(magnitude), count);
    }
    total += count;
  }

  /**
   * Adds one whole number, as the nearest double to it (ties to even). Engine connectors call
   * this for integer columns instead of casting.
   */
  public void addLong(long value) {
    add(DoubleConversion.ofLong(value), 1L);
  }

  /**
   * Adds one decimal, {@code unscaledValue × 10^(−scale)}, as the nearest double to its exact
   * value (ties to even). A decimal too large for a double is skipped, as an infinity is.
   * Engine connectors call this for decimal columns instead of casting.
   */
  public void addDecimal(BigInteger unscaledValue, int scale) {
    add(DoubleConversion.ofDecimal(unscaledValue, scale), 1L);
  }

  /** Adds one decimal; see {@link #addDecimal(BigInteger, int)}. */
  public void addDecimal(BigDecimal value) {
    addDecimal(value.unscaledValue(), value.scale());
  }

  /**
   * Merges {@code other} into this sketch. One scaling factor must be a whole multiple of the
   * other; the result keeps the coarser (smaller) factor, so this sketch's factor drops when
   * {@code other} is coarser. {@code other} is not modified.
   *
   * @throws IllegalArgumentException if neither factor divides the other
   * @throws ArithmeticException if a count would reach 2^56 or the total would exceed 2^63 − 1;
   *     this sketch is left unchanged
   */
  public void merge(EulerSketch other) {
    Objects.requireNonNull(other, "other");
    if (m % other.m != 0 && other.m % m != 0) {
      throw new IllegalArgumentException(
          "cannot merge scaling factors " + m + " and " + other.m + ": neither divides the other");
    }
    if (other.total > Long.MAX_VALUE - total) {
      throw new ArithmeticException("total count would exceed 2^63 - 1");
    }
    if (other.zeroCount > MAX_BUCKET_COUNT - zeroCount) {
      throw new ArithmeticException("zero count would reach 2^56");
    }
    int target = Math.min(m, other.m);
    boolean foldThis = m > target;

    Store pos = positive;
    Store neg = negative;
    if (foldThis) {
      pos = pos.folded(m / target);
      neg = neg.folded(m / target);
    }
    Store otherPos = other.positive;
    Store otherNeg = other.negative;
    if (other.m > target) {
      otherPos = otherPos.folded(other.m / target);
      otherNeg = otherNeg.folded(other.m / target);
    }
    if (!foldThis) {
      // Adding in place: check everything first so a failure leaves this sketch untouched.
      pos.checkAddAll(otherPos);
      neg.checkAddAll(otherNeg);
    }
    pos.addAll(otherPos);
    neg.addAll(otherNeg);

    long otherZero = other.zeroCount;
    long otherTotal = other.total;
    positive = pos;
    negative = neg;
    zeroCount += otherZero;
    total += otherTotal;
    if (foldThis) {
      setScalingFactor(target);
    }
  }

  /**
   * The value at quantile q, or empty for a sketch with no values.
   *
   * <p>The spec defines the answer by a walk from the most negative bucket upward. For q above
   * 0.5 this walks from the most positive bucket downward instead, which usually reaches the
   * answer sooner; both walks always select the same bucket (see {@link #walkDown}).
   *
   * @throws IllegalArgumentException if q is NaN or outside 0 to 1
   */
  public OptionalDouble quantile(double q) {
    if (!(q >= 0.0 && q <= 1.0)) {
      throw new IllegalArgumentException("quantile must be from 0 to 1, got " + q);
    }
    if (total == 0) {
      return OptionalDouble.empty();
    }
    double rank = q * (double) (total - 1);
    return OptionalDouble.of(q > 0.5 ? walkDown(rank) : walkUp(rank));
  }

  /**
   * The spec's walk: negative store from its highest index down, the zero count, then the
   * positive store from its lowest index up, stopping at the first bucket whose running total,
   * as a double, exceeds the rank. The sketch must not be empty.
   */
  double walkUp(double rank) {
    long running = 0;
    int[] neg = negative.sortedKeys();
    for (int j = neg.length - 1; j >= 0; j--) {
      running += negative.get(neg[j]);
      if ((double) running > rank) {
        return -value(neg[j]);
      }
    }
    if (zeroCount > 0) {
      running += zeroCount;
      if ((double) running > rank) {
        return 0.0;
      }
    }
    int[] pos = positive.sortedKeys();
    for (int j = 0; j < pos.length; j++) {
      running += positive.get(pos[j]);
      if ((double) running > rank) {
        return value(pos[j]);
      }
    }
    // Only reachable when the total is above 2^53: use the last bucket of the walk.
    if (pos.length > 0) {
      return value(pos[pos.length - 1]);
    }
    if (zeroCount > 0) {
      return 0.0;
    }
    return -value(neg[0]);
  }

  /**
   * The same walk in reverse, selecting exactly the bucket {@link #walkUp} selects.
   *
   * <p>Number the buckets 1 to n in the spec's order and let C(j) be the running total through
   * bucket j, with C(0) = 0. The spec picks the first j whose C(j), as a double, exceeds the
   * rank, or bucket n if none does. Converting to a double never reorders totals, so that test
   * is false up to some bucket and true from there on. The answer is therefore the highest j
   * whose predecessor fails the test: walking down from n, stop at the first bucket where
   * C(j − 1), as a double, does not exceed the rank. C(j − 1) is the exact total minus the counts
   * of bucket j and everything above it, in whole numbers, so no rounding differs from the
   * upward walk. If no bucket passes the test at all, C(n − 1) fails it and bucket n is returned,
   * which is the spec's fallback; C(0) = 0 never exceeds a rank, so the walk always stops.
   */
  double walkDown(double rank) {
    long below = total; // C(j − 1) once bucket j's count has been taken off
    int[] pos = positive.sortedKeys();
    for (int j = pos.length - 1; j >= 0; j--) {
      below -= positive.get(pos[j]);
      if (!((double) below > rank)) {
        return value(pos[j]);
      }
    }
    if (zeroCount > 0) {
      below -= zeroCount;
      if (!((double) below > rank)) {
        return 0.0;
      }
    }
    int[] neg = negative.sortedKeys();
    for (int j = 0; j < neg.length; j++) {
      below -= negative.get(neg[j]);
      if (!((double) below > rank)) {
        return -value(neg[j]);
      }
    }
    throw new IllegalStateException("bucket counts do not add up to the total");
  }

  // ---- Bounds, sums and subtraction (see the section of that name in docs/SPEC.md) ----

  /** The margin by which a bucket's computed edges are moved outward: 2^−36. */
  private static final double BOUND_MARGIN = 0x1.0p-36;

  // Where a value sits on the quantile walk: before every bucket, in the negative store, at the
  // zero count, in the positive store, or after every bucket.
  private static final int BEFORE_ALL = -2;
  private static final int NEGATIVE = -1;
  private static final int ZERO = 0;
  private static final int POSITIVE = 1;
  private static final int AFTER_ALL = 2;

  /** The part of the walk a value belongs to. x must not be NaN. */
  private int groupOf(double x) {
    if (x == Double.NEGATIVE_INFINITY) {
      return BEFORE_ALL;
    }
    if (x == Double.POSITIVE_INFINITY) {
      return AFTER_ALL;
    }
    if (Math.abs(x) <= zeroThreshold) {
      return ZERO;
    }
    return x > 0.0 ? POSITIVE : NEGATIVE;
  }

  /** B: the total of all counts before a position on the walk. */
  private long countBefore(int group, int index) {
    if (group == BEFORE_ALL) {
      return 0;
    }
    if (group == AFTER_ALL) {
      return total;
    }
    long before = 0;
    int[] neg = negative.sortedKeys();
    if (group == NEGATIVE) {
      for (int j = neg.length - 1; j >= 0 && neg[j] > index; j--) {
        before += negative.get(neg[j]);
      }
      return before;
    }
    for (int key : neg) {
      before += negative.get(key);
    }
    if (group == ZERO) {
      return before;
    }
    before += zeroCount;
    int[] pos = positive.sortedKeys();
    for (int j = 0; j < pos.length && pos[j] < index; j++) {
      before += positive.get(pos[j]);
    }
    return before;
  }

  /** c: the count at a position on the walk. */
  private long countAt(int group, int index) {
    switch (group) {
      case NEGATIVE:
        return negative.get(index);
      case ZERO:
        return zeroCount;
      case POSITIVE:
        return positive.get(index);
      default:
        return 0;
    }
  }

  private static void requireNotNaN(double x, String name) {
    if (Double.isNaN(x)) {
      throw new IllegalArgumentException(name + " must not be NaN");
    }
  }

  private static RankBounds rankBoundsOf(long before, long at, long total) {
    BigInteger n = BigInteger.valueOf(total);
    return new RankBounds(
        ExactMath.ratio(BigInteger.valueOf(before), n, 0, ExactMath.DOWN),
        ExactMath.ratio(BigInteger.valueOf(before).add(BigInteger.valueOf(at)), n, 0, ExactMath.UP));
  }

  /**
   * The certain range that holds the rank of {@code value}: the fraction of this sketch's values
   * at or below it. Empty for a sketch with no values. −∞ gives 0 and 0, and +∞ gives 1 and 1.
   *
   * <p>The bounds are certain, but nothing is promised about how far apart they are: the gap is
   * the share of all values that fell in the value's own bucket.
   *
   * @throws IllegalArgumentException if value is NaN
   */
  public Optional<RankBounds> rankBounds(double value) {
    requireNotNaN(value, "value");
    if (total == 0) {
      return Optional.empty();
    }
    int group = groupOf(value);
    int index = group == POSITIVE || group == NEGATIVE ? index(Math.abs(value)) : 0;
    return Optional.of(rankBoundsOf(countBefore(group, index), countAt(group, index), total));
  }

  /**
   * The certain range that holds the number of values v with {@code low < v <= high}. −∞ and +∞
   * mean no limit on that side. An empty sketch gives 0 and 0.
   *
   * @throws IllegalArgumentException if a threshold is NaN or low is above high
   */
  public CountBounds countBetweenBounds(double low, double high) {
    requireNotNaN(low, "low");
    requireNotNaN(high, "high");
    if (low > high) {
      throw new IllegalArgumentException("low must not be above high, got " + low + " and " + high);
    }
    if (low == high) {
      return new CountBounds(0, 0);
    }
    int lowGroup = groupOf(low);
    int lowIndex = lowGroup == POSITIVE || lowGroup == NEGATIVE ? index(Math.abs(low)) : 0;
    int highGroup = groupOf(high);
    int highIndex = highGroup == POSITIVE || highGroup == NEGATIVE ? index(Math.abs(high)) : 0;
    long atLow = countAt(lowGroup, lowIndex);
    if (lowGroup == highGroup && lowIndex == highIndex) {
      return new CountBounds(0, atLow);
    }
    long atHigh = countAt(highGroup, highIndex);
    long between = countBefore(highGroup, highIndex) - countBefore(lowGroup, lowIndex) - atLow;
    return new CountBounds(between, between + atLow + atHigh);
  }

  /** The lower value bound of positive bucket i: exp(i / s) × (1 − 2^−36). */
  private double lowerEdge(int index) {
    return StrictMath.exp((double) index / s) * (1.0 - BOUND_MARGIN);
  }

  /**
   * The upper value bound of positive bucket i: exp((i + 1) / s) × (1 + 2^−36), or the largest
   * finite double when that is infinite.
   */
  private double upperEdge(int index) {
    double v = StrictMath.exp((double) (index + 1) / s) * (1.0 + BOUND_MARGIN);
    return Double.isInfinite(v) ? Double.MAX_VALUE : v;
  }

  /**
   * The value at quantile q with the bounds on that value and on its rank, or empty for a
   * sketch with no values. The value is exactly what {@link #quantile} returns.
   *
   * @throws IllegalArgumentException if q is NaN or outside 0 to 1
   */
  public Optional<QuantileWithBounds> quantileWithBounds(double q) {
    if (!(q >= 0.0 && q <= 1.0)) {
      throw new IllegalArgumentException("quantile must be from 0 to 1, got " + q);
    }
    if (total == 0) {
      return Optional.empty();
    }
    double rank = q * (double) (total - 1);

    // The spec's walk, keeping the selected bucket: the first whose running total, as a double,
    // exceeds the rank, or the last bucket of the walk if none does.
    int group = BEFORE_ALL;
    int index = 0;
    long before = 0;
    long at = 0;
    long running = 0;
    boolean found = false;
    int[] neg = negative.sortedKeys();
    for (int j = neg.length - 1; j >= 0 && !found; j--) {
      group = NEGATIVE;
      index = neg[j];
      before = running;
      at = negative.get(index);
      running += at;
      found = (double) running > rank;
    }
    if (!found && zeroCount > 0) {
      group = ZERO;
      index = 0;
      before = running;
      at = zeroCount;
      running += at;
      found = (double) running > rank;
    }
    int[] pos = positive.sortedKeys();
    for (int j = 0; j < pos.length && !found; j++) {
      group = POSITIVE;
      index = pos[j];
      before = running;
      at = positive.get(index);
      running += at;
      found = (double) running > rank;
    }

    double value;
    double valueLower;
    double valueUpper;
    if (group == POSITIVE) {
      value = value(index);
      valueLower = lowerEdge(index);
      valueUpper = upperEdge(index);
    } else if (group == NEGATIVE) {
      value = -value(index);
      valueLower = -upperEdge(index);
      valueUpper = -lowerEdge(index);
    } else {
      value = 0.0;
      valueLower = -zeroThreshold;
      valueUpper = zeroThreshold;
    }
    RankBounds ranks = rankBoundsOf(before, at, total);
    return Optional.of(
        new QuantileWithBounds(value, valueLower, valueUpper, ranks.lower(), ranks.upper()));
  }

  // Which number of each bucket a sum uses.
  private static final int ESTIMATE = 0;
  private static final int LOWER = 1;
  private static final int UPPER = 2;

  /**
   * The exact sum of count × value over every bucket, as a whole number of units of 2^−1074.
   * {@code which} picks v̂, the lower value bounds or the upper value bounds; the zero count
   * adds nothing to the estimate, and −t or t per value to the bounds.
   */
  private BigInteger exactSum(int which) {
    BigInteger sum = BigInteger.ZERO;
    for (int key : positive.sortedKeys()) {
      double v = which == ESTIMATE ? value(key) : which == LOWER ? lowerEdge(key) : upperEdge(key);
      sum = sum.add(ExactMath.scaled(v).multiply(BigInteger.valueOf(positive.get(key))));
    }
    for (int key : negative.sortedKeys()) {
      double v = which == ESTIMATE ? value(key) : which == LOWER ? upperEdge(key) : lowerEdge(key);
      sum = sum.subtract(ExactMath.scaled(v).multiply(BigInteger.valueOf(negative.get(key))));
    }
    if (which != ESTIMATE && zeroCount > 0) {
      BigInteger zeros = ExactMath.scaled(zeroThreshold).multiply(BigInteger.valueOf(zeroCount));
      sum = which == LOWER ? sum.subtract(zeros) : sum.add(zeros);
    }
    return sum;
  }

  private static double requireFiniteSum(double sum) {
    if (Double.isInfinite(sum)) {
      throw new ArithmeticException("the sum is too large for a double");
    }
    return sum;
  }

  /**
   * The estimated sum of the values, or empty for a sketch with no values: the exact sum of
   * every bucket's count times the value reported for that bucket, rounded once to the nearest
   * double. It is an estimate within the sketch's relative accuracy for values of one sign, not
   * an exact total.
   *
   * @throws ArithmeticException if the sum is too large for a double
   */
  public OptionalDouble sum() {
    if (total == 0) {
      return OptionalDouble.empty();
    }
    return OptionalDouble.of(
        requireFiniteSum(
            ExactMath.ratio(
                exactSum(ESTIMATE), BigInteger.ONE, ExactMath.DOUBLE_SCALE, ExactMath.NEAREST)));
  }

  /**
   * The estimated mean of the values, or empty for a sketch with no values: the exact sum of
   * {@link #sum} divided by the count, rounded once to the nearest double. It never overflows.
   */
  public OptionalDouble mean() {
    if (total == 0) {
      return OptionalDouble.empty();
    }
    return OptionalDouble.of(
        ExactMath.ratio(
            exactSum(ESTIMATE),
            BigInteger.valueOf(total),
            ExactMath.DOUBLE_SCALE,
            ExactMath.NEAREST));
  }

  /**
   * The estimated sum with a lower and an upper bound that always contain the true sum, or
   * empty for a sketch with no values.
   *
   * @throws ArithmeticException if the sum or a bound is too large for a double
   */
  public Optional<ValueWithBounds> sumWithBounds() {
    if (total == 0) {
      return Optional.empty();
    }
    return Optional.of(valueWithBounds(BigInteger.ONE, true));
  }

  /**
   * The estimated mean with a lower and an upper bound that always contain the true mean, or
   * empty for a sketch with no values.
   */
  public Optional<ValueWithBounds> meanWithBounds() {
    if (total == 0) {
      return Optional.empty();
    }
    return Optional.of(valueWithBounds(BigInteger.valueOf(total), false));
  }

  private ValueWithBounds valueWithBounds(BigInteger divisor, boolean checked) {
    int scale = ExactMath.DOUBLE_SCALE;
    double value = ExactMath.ratio(exactSum(ESTIMATE), divisor, scale, ExactMath.NEAREST);
    double lower = ExactMath.ratio(exactSum(LOWER), divisor, scale, ExactMath.DOWN);
    double upper = ExactMath.ratio(exactSum(UPPER), divisor, scale, ExactMath.UP);
    if (checked) {
      requireFiniteSum(value);
      requireFiniteSum(lower);
      requireFiniteSum(upper);
    }
    return new ValueWithBounds(value, lower, upper);
  }

  /**
   * Removes {@code other}'s counts from this sketch: the inverse of {@link #merge}. One scaling
   * factor must be a whole multiple of the other; the result keeps the coarser (smaller) factor,
   * so this sketch's factor drops when {@code other} is coarser. {@code other} is not modified.
   *
   * <p>The sketch holds counts, not values, so this cannot tell whether {@code other} was ever
   * merged in: it succeeds whenever every count is large enough.
   *
   * @throws IllegalArgumentException if neither factor divides the other
   * @throws ArithmeticException if folding the finer sketch would take a count to 2^56, or if a
   *     count would go below zero; this sketch is left unchanged
   */
  public void subtract(EulerSketch other) {
    Objects.requireNonNull(other, "other");
    if (m % other.m != 0 && other.m % m != 0) {
      throw new IllegalArgumentException(
          "cannot subtract scaling factors " + m + " and " + other.m
              + ": neither divides the other");
    }
    int target = Math.min(m, other.m);
    Store pos = m > target ? positive.folded(m / target) : positive;
    Store neg = m > target ? negative.folded(m / target) : negative;
    Store otherPos = other.m > target ? other.positive.folded(other.m / target) : other.positive;
    Store otherNeg = other.m > target ? other.negative.folded(other.m / target) : other.negative;
    if (other.zeroCount > zeroCount) {
      throw new ArithmeticException("the zero count would go below zero");
    }
    Store newPos = difference(pos, otherPos);
    Store newNeg = difference(neg, otherNeg);

    long otherZero = other.zeroCount;
    long otherTotal = other.total;
    positive = newPos;
    negative = newNeg;
    zeroCount -= otherZero;
    total -= otherTotal;
    if (m > target) {
      setScalingFactor(target);
    }
  }

  /** A new store holding a's counts minus b's, without the buckets that reach 0. */
  private static Store difference(Store a, Store b) {
    for (int key : b.sortedKeys()) {
      if (b.get(key) > a.get(key)) {
        throw new ArithmeticException("the count of bucket " + key + " would go below zero");
      }
    }
    Store out = new Store();
    for (int key : a.sortedKeys()) {
      long left = a.get(key) - b.get(key);
      if (left > 0) {
        out.add(key, left);
      }
    }
    return out;
  }

  // ---- Two-sample tests (see the section of that name in docs/SPEC.md) ----

  /** This sketch folded to a coarser factor that divides its own, or itself when they match. */
  private EulerSketch foldedTo(int target) {
    if (m == target) {
      return this;
    }
    EulerSketch out = new EulerSketch(target);
    out.positive = positive.folded(m / target);
    out.negative = negative.folded(m / target);
    out.zeroCount = zeroCount;
    out.total = total;
    return out;
  }

  private int commonFactor(EulerSketch other) {
    Objects.requireNonNull(other, "other");
    if (m % other.m != 0 && other.m % m != 0) {
      throw new IllegalArgumentException(
          "cannot compare scaling factors " + m + " and " + other.m
              + ": neither divides the other");
    }
    return Math.min(m, other.m);
  }

  /** The counts in the quantile walk's order, each with a key that grows along the walk. */
  private void walk(long[] keys, long[] counts) {
    int n = 0;
    int[] neg = negative.sortedKeys();
    for (int j = neg.length - 1; j >= 0; j--) {
      keys[n] = -(1L << 32) - neg[j];
      counts[n++] = negative.get(neg[j]);
    }
    if (zeroCount > 0) {
      keys[n] = 0;
      counts[n++] = zeroCount;
    }
    for (int key : positive.sortedKeys()) {
      keys[n] = (1L << 32) + key;
      counts[n++] = positive.get(key);
    }
  }

  private int walkLength() {
    return negative.size() + positive.size() + (zeroCount > 0 ? 1 : 0);
  }

  /** p = erfc(sqrt(z² / 2)), with z² the exact ratio rounded once to the nearest double. */
  private static double pValue(BigInteger numerator, BigInteger denominator) {
    double zSquared = ExactMath.ratio(numerator, denominator, 0, ExactMath.NEAREST);
    double h = zSquared / 2.0;
    double x = Math.sqrt(h);
    return Erfc.erfc(x);
  }

  /**
   * The Mann-Whitney test of this sketch, A, against {@code other}, B: whether A's values tend
   * to be larger. A pair of values in one bucket counts as a tie. Empty if either sketch has no
   * values. The finer sketch is folded to the coarser factor first; neither is modified.
   *
   * @throws IllegalArgumentException if neither scaling factor divides the other
   * @throws ArithmeticException if folding the finer sketch would take a count to 2^56
   */
  public Optional<MannWhitneyResult> mannWhitney(EulerSketch other) {
    int target = commonFactor(other);
    if (total == 0 || other.total == 0) {
      return Optional.empty();
    }
    EulerSketch a = foldedTo(target);
    EulerSketch b = other.foldedTo(target);
    int lengthA = a.walkLength();
    int lengthB = b.walkLength();
    long[] keysA = new long[lengthA];
    long[] countsA = new long[lengthA];
    long[] keysB = new long[lengthB];
    long[] countsB = new long[lengthB];
    a.walk(keysA, countsA);
    b.walk(keysB, countsB);

    BigInteger uLow = BigInteger.ZERO; // Σ a × cumB
    BigInteger ties = BigInteger.ZERO; // T = Σ a × b
    BigInteger e = BigInteger.ZERO; // E = Σ ((a + b)^3 − (a + b))
    BigInteger cumB = BigInteger.ZERO;
    int i = 0;
    int j = 0;
    while (i < lengthA || j < lengthB) {
      long key;
      if (j >= lengthB || (i < lengthA && keysA[i] <= keysB[j])) {
        key = keysA[i];
      } else {
        key = keysB[j];
      }
      BigInteger countA = BigInteger.ZERO;
      BigInteger countB = BigInteger.ZERO;
      if (i < lengthA && keysA[i] == key) {
        countA = BigInteger.valueOf(countsA[i++]);
      }
      if (j < lengthB && keysB[j] == key) {
        countB = BigInteger.valueOf(countsB[j++]);
      }
      uLow = uLow.add(countA.multiply(cumB));
      ties = ties.add(countA.multiply(countB));
      BigInteger both = countA.add(countB);
      e = e.add(both.pow(3).subtract(both));
      cumB = cumB.add(countB);
    }

    BigInteger nA = BigInteger.valueOf(a.total);
    BigInteger nB = BigInteger.valueOf(b.total);
    BigInteger n = nA.add(nB);
    BigInteger pairs = nA.multiply(nB);
    BigInteger twice = uLow.shiftLeft(1).add(ties); // 2 U_low + T
    double probability = ExactMath.ratio(twice, pairs.shiftLeft(1), 0, ExactMath.NEAREST);
    double lower = ExactMath.ratio(uLow, pairs, 0, ExactMath.DOWN);
    double upper = ExactMath.ratio(uLow.add(ties), pairs, 0, ExactMath.UP);

    BigInteger spread = n.pow(3).subtract(n).subtract(e); // N^3 − N − E
    OptionalDouble p = OptionalDouble.empty();
    if (spread.signum() != 0) {
      BigInteger centered = twice.subtract(pairs);
      BigInteger numerator =
          BigInteger.valueOf(3)
              .multiply(centered.multiply(centered))
              .multiply(n)
              .multiply(n.subtract(BigInteger.ONE));
      p = OptionalDouble.of(pValue(numerator, pairs.multiply(spread)));
    }
    return Optional.of(new MannWhitneyResult(probability, lower, upper, p));
  }

  /**
   * The threshold test of this sketch, A, against {@code other}, B: whether the share of values
   * above {@code threshold} differs. The split is at the top of the threshold's bucket, so
   * values in the threshold's own bucket count as not above. Empty if either sketch has no
   * values. The finer sketch is folded to the coarser factor first; neither is modified.
   *
   * @throws IllegalArgumentException if threshold is NaN or neither scaling factor divides the
   *     other
   * @throws ArithmeticException if folding the finer sketch would take a count to 2^56
   */
  public Optional<ThresholdTestResult> thresholdTest(EulerSketch other, double threshold) {
    int target = commonFactor(other);
    requireNotNaN(threshold, "threshold");
    if (total == 0 || other.total == 0) {
      return Optional.empty();
    }
    EulerSketch a = foldedTo(target);
    EulerSketch b = other.foldedTo(target);
    int group = a.groupOf(threshold);
    int index = group == POSITIVE || group == NEGATIVE ? a.index(Math.abs(threshold)) : 0;
    BigInteger nA = BigInteger.valueOf(a.total);
    BigInteger nB = BigInteger.valueOf(b.total);
    BigInteger kA =
        BigInteger.valueOf(a.total - a.countBefore(group, index) - a.countAt(group, index));
    BigInteger kB =
        BigInteger.valueOf(b.total - b.countBefore(group, index) - b.countAt(group, index));
    BigInteger n = nA.add(nB);
    BigInteger k = kA.add(kB);
    double shareA = ExactMath.ratio(kA, nA, 0, ExactMath.NEAREST);
    double shareB = ExactMath.ratio(kB, nB, 0, ExactMath.NEAREST);

    OptionalDouble p = OptionalDouble.empty();
    if (k.signum() != 0 && !k.equals(n)) {
      BigInteger cross = kA.multiply(nB).subtract(kB.multiply(nA));
      BigInteger numerator = n.multiply(cross.multiply(cross));
      BigInteger denominator = nA.multiply(nB).multiply(k).multiply(n.subtract(k));
      p = OptionalDouble.of(pValue(numerator, denominator));
    }
    return Optional.of(new ThresholdTestResult(shareA, shareB, p));
  }

  /**
   * Encodes this sketch in its canonical byte form: the same sketch always gives the same bytes.
   *
   * @throws ArithmeticException if a count has reached 2^56
   */
  public byte[] encode() {
    return Codec.encode(this);
  }

  /**
   * Decodes a sketch. Well-formed but non-canonical bytes are accepted.
   *
   * @throws MalformedSketchException if the bytes are not a well-formed v1 sketch
   */
  public static EulerSketch decode(byte[] bytes) {
    return Codec.decode(bytes, EulerSketch::new);
  }

  /**
   * This sketch's text form, for copying between engines and languages: the canonical bytes in
   * standard Base64 with padding, on one line.
   *
   * @throws ArithmeticException if a count has reached 2^56
   */
  public String toText() {
    return SketchText.encode(encode());
  }

  /**
   * Reads a sketch from its text form. Spaces and line breaks are ignored; what remains must be
   * padded standard Base64, and the bytes it holds are then read as {@link #decode} reads them.
   *
   * @throws MalformedSketchException if the text is not Base64 or the bytes are not a
   *     well-formed v1 sketch
   */
  public static EulerSketch fromText(CharSequence text) {
    return decode(SketchText.decode(text));
  }

  /** An independent copy of this sketch. */
  public EulerSketch copy() {
    EulerSketch out = new EulerSketch(m);
    copyInto(out);
    return out;
  }

  /** Copies this sketch's counts into an empty sketch with the same factor. */
  final void copyInto(EulerSketch out) {
    out.zeroCount = zeroCount;
    out.positive = positive.copy();
    out.negative = negative.copy();
    out.total = total;
  }
}
