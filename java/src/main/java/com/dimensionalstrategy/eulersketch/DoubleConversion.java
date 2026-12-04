package com.dimensionalstrategy.eulersketch;

import java.math.BigInteger;

/**
 * Converts exact numbers to doubles the way docs/SPEC.md requires: the input's exact value,
 * rounded once to the nearest double, ties to even. Every implementation and every engine
 * connector goes through these steps instead of an engine's own cast, so the same number lands in
 * the same bucket everywhere.
 */
public final class DoubleConversion {
  private DoubleConversion() {}

  /** The nearest double to a signed 64-bit integer, ties to even. */
  public static double ofLong(long value) {
    // The Java language defines this cast as IEEE 754 round to nearest.
    return (double) value;
  }

  /**
   * The nearest double to the decimal {@code unscaledValue × 10^(−scale)}, ties to even.
   *
   * <p>A value too large for a double gives positive or negative infinity, which a sketch skips
   * like any other infinity. A value too small gives zero. The work is done in whole numbers, so
   * the result does not depend on the platform or the Java version.
   *
   * @param unscaledValue the decimal's digits as a whole number, of any length
   * @param scale the number of those digits that sit after the decimal point; may be negative
   */
  public static double ofDecimal(BigInteger unscaledValue, int scale) {
    int sign = unscaledValue.signum();
    if (sign == 0) {
      return 0.0;
    }
    BigInteger num = unscaledValue.abs();

    // Bound the value by powers of ten first, so a huge scale never builds a huge power:
    // 10^low <= |value| < 10^high, using 0.30102 < log10(2) < 0.30103.
    long bits = num.bitLength();
    long high = (bits * 30103 + 99999) / 100000 - (long) scale;
    long low = ((bits - 1) * 30102) / 100000 - (long) scale;
    if (low >= 309) {
      // At least 10^309, above the largest finite double.
      return sign < 0 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }
    if (high <= -324) {
      // Below 10^-324, less than half the smallest subnormal double.
      return sign < 0 ? -0.0 : 0.0;
    }

    BigInteger den = BigInteger.ONE;
    if (scale > 0) {
      den = BigInteger.TEN.pow(scale);
    } else if (scale < 0) {
      num = num.multiply(BigInteger.TEN.pow(-scale));
    }

    // q = floor(num × 2^shift / den), with shift chosen so that 2^54 <= q < 2^56: at least two
    // bits more than a double keeps. sticky records whether the division left a remainder.
    int shift = 55 - (num.bitLength() - den.bitLength());
    BigInteger[] qr =
        shift >= 0
            ? num.shiftLeft(shift).divideAndRemainder(den)
            : num.divideAndRemainder(den.shiftLeft(-shift));
    long q = qr[0].longValue();
    boolean sticky = qr[1].signum() != 0;

    int length = 64 - Long.numberOfLeadingZeros(q); // 55 or 56
    int exponent = length - 1 - shift; // 2^exponent <= |value| < 2^(exponent + 1)
    if (exponent > 1023) {
      return sign < 0 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }
    // Low bits of q to round away: all but 53 for a normal double; for a subnormal, everything
    // below 2^-1074.
    int drop = exponent >= -1022 ? length - 53 : shift - 1074;
    if (drop > length + 1) {
      return sign < 0 ? -0.0 : 0.0; // below half the smallest subnormal
    }
    long mantissa = q >>> drop;
    long rest = q & ((1L << drop) - 1);
    long half = 1L << (drop - 1);
    if (rest > half || (rest == half && (sticky || (mantissa & 1) == 1))) {
      mantissa++;
    }
    // mantissa is at most 2^53, so the cast is exact, and scalb only moves the exponent: it
    // overflows to infinity exactly when the rounded value is 2^1024.
    double magnitude = Math.scalb((double) mantissa, drop - shift);
    return sign < 0 ? -magnitude : magnitude;
  }
}
