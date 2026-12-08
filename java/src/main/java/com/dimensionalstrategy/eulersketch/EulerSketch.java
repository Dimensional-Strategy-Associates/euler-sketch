package com.dimensionalstrategy.eulersketch;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;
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
