package com.dimensionalstrategy.eulersketch;

import java.math.BigInteger;

/**
 * Exact whole-number arithmetic for the bounds, sums and tests: a result is formed exactly and
 * rounded once to a double (see "Bounds, sums and subtraction" in docs/SPEC.md).
 */
final class ExactMath {
  private ExactMath() {}

  /** Round to the nearest double, ties to even. */
  static final int NEAREST = 0;
  /** Round toward minus infinity: a lower bound. */
  static final int DOWN = 1;
  /** Round toward plus infinity: an upper bound. */
  static final int UP = 2;

  /** Every double is a whole number times 2^−1074. */
  static final int DOUBLE_SCALE = -1074;

  /** The whole number d × 2^1074, exactly. {@code d} must be finite. */
  static BigInteger scaled(double d) {
    long bits = Double.doubleToRawLongBits(d);
    int exponent = (int) ((bits >>> 52) & 0x7ff);
    long fraction = bits & 0x000fffffffffffffL;
    BigInteger magnitude =
        exponent == 0
            ? BigInteger.valueOf(fraction)
            : BigInteger.valueOf(fraction | (1L << 52)).shiftLeft(exponent - 1);
    return bits < 0 ? magnitude.negate() : magnitude;
  }

  /**
   * The exact number {@code numerator / denominator × 2^exponent} rounded once to a double.
   * {@code denominator} must be positive.
   *
   * <p>With {@link #NEAREST} the result is infinite when the magnitude is at or above
   * 2^1024 − 2^970. With {@link #DOWN} and {@link #UP} it is infinite whenever the exact
   * magnitude is above the largest finite double, in either direction, so a caller can treat
   * every infinity as "too large". A zero result is always +0.0.
   */
  static double ratio(BigInteger numerator, BigInteger denominator, int exponent, int mode) {
    int sign = numerator.signum();
    if (sign == 0) {
      return 0.0;
    }
    BigInteger num = numerator.abs();
    // Rounding of the magnitude: to nearest, toward zero or away from zero.
    boolean nearest = mode == NEAREST;
    boolean away = (mode == UP && sign > 0) || (mode == DOWN && sign < 0);

    // q = floor(num × 2^shift / den), with shift chosen so that 2^54 <= q < 2^56: at least two
    // bits more than a double keeps. sticky records whether the division left a remainder.
    int shift = 55 - (num.bitLength() - denominator.bitLength());
    BigInteger[] qr =
        shift >= 0
            ? num.shiftLeft(shift).divideAndRemainder(denominator)
            : num.divideAndRemainder(denominator.shiftLeft(-shift));
    long q = qr[0].longValue();
    boolean sticky = qr[1].signum() != 0;

    int length = 64 - Long.numberOfLeadingZeros(q); // 55 or 56
    // The magnitude is (q + a fraction) × 2^scale, and 2^top <= magnitude < 2^(top + 1).
    long scale = (long) exponent - shift;
    long top = length - 1 + scale;
    double magnitude;
    if (top > 1023) {
      magnitude = Double.POSITIVE_INFINITY;
    } else {
      // Low bits of q to round away: all but 53 for a normal double; for a subnormal,
      // everything below 2^-1074.
      long drop = top >= -1022 ? length - 53 : -1074 - scale;
      long mantissa;
      boolean inexact;
      boolean up;
      if (drop > length + 1) {
        // Below a quarter of the smallest subnormal.
        mantissa = 0;
        inexact = true;
        up = away;
      } else {
        int d = (int) drop;
        mantissa = q >>> d;
        long rest = q & ((1L << d) - 1);
        long half = 1L << (d - 1);
        inexact = rest != 0 || sticky;
        if (nearest) {
          up = rest > half || (rest == half && (sticky || (mantissa & 1) == 1));
        } else {
          up = away && inexact;
        }
      }
      if (up) {
        mantissa++;
      }
      // mantissa is at most 2^53, so the cast is exact, and scalb only moves the exponent: it
      // overflows to infinity exactly when the rounded value is 2^1024.
      magnitude = Math.scalb((double) mantissa, (int) (scale + drop));
      if (!nearest && !away && inexact && magnitude == Double.MAX_VALUE) {
        // Rounded toward zero onto the largest finite double: the exact magnitude is above it.
        magnitude = Double.POSITIVE_INFINITY;
      }
    }
    // A result that rounds to zero is +0.0, whatever the sign of the exact number.
    return sign < 0 && magnitude != 0.0 ? -magnitude : magnitude;
  }
}
