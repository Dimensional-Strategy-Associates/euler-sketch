package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DoubleConversionTest {

  private static void same(double expected, double actual, String what) {
    assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual),
        what + ": expected " + Double.toHexString(expected) + ", got " + Double.toHexString(actual));
  }

  private static double dec(String unscaled, int scale) {
    return DoubleConversion.ofDecimal(new BigInteger(unscaled), scale);
  }

  /**
   * An independent answer: the two doubles either side of the exact value, compared as exact
   * decimals. Slow and obvious, where the library is fast and careful.
   */
  private static double reference(BigInteger unscaled, int scale) {
    BigDecimal exact = new BigDecimal(unscaled, scale);
    if (exact.signum() == 0) {
      return 0.0;
    }
    BigDecimal magnitude = exact.abs();
    double sign = exact.signum();
    BigDecimal max = new BigDecimal(Double.MAX_VALUE);
    // Halfway between the largest double and 2^1024 rounds up to infinity (the tie goes to the
    // even mantissa, which is the one past the top).
    BigDecimal overflow = max.add(new BigDecimal(Math.ulp(Double.MAX_VALUE)).divide(new BigDecimal(2)));
    if (magnitude.compareTo(overflow) >= 0) {
      return sign * Double.POSITIVE_INFINITY;
    }
    // Find the largest double that is not above the value by bisecting on the bit pattern.
    long lo = 0L;
    long hi = Double.doubleToLongBits(Double.MAX_VALUE);
    while (lo < hi) {
      long mid = lo + (hi - lo + 1) / 2;
      if (new BigDecimal(Double.longBitsToDouble(mid)).compareTo(magnitude) <= 0) {
        lo = mid;
      } else {
        hi = mid - 1;
      }
    }
    double below = Double.longBitsToDouble(lo);
    if (new BigDecimal(below).compareTo(magnitude) == 0 || lo == Double.doubleToLongBits(Double.MAX_VALUE)) {
      return sign * below;
    }
    double above = Double.longBitsToDouble(lo + 1);
    int cmp = magnitude.subtract(new BigDecimal(below)).compareTo(new BigDecimal(above).subtract(magnitude));
    if (cmp < 0) {
      return sign * below;
    }
    if (cmp > 0) {
      return sign * above;
    }
    return sign * ((lo & 1) == 0 ? below : above);
  }

  @Test
  void longsRoundToNearestEven() {
    same(0.0, DoubleConversion.ofLong(0), "0");
    same(-1.0, DoubleConversion.ofLong(-1), "-1");
    same(0x1.0p53, DoubleConversion.ofLong(9007199254740992L), "2^53");
    same(0x1.0p53, DoubleConversion.ofLong(9007199254740993L), "2^53 + 1, tie to even");
    same(0x1.0000000000001p53, DoubleConversion.ofLong(9007199254740994L), "2^53 + 2");
    same(0x1.0000000000002p53, DoubleConversion.ofLong(9007199254740995L), "2^53 + 3, tie to even");
    same(0x1.0p63, DoubleConversion.ofLong(Long.MAX_VALUE), "2^63 - 1");
    same(-0x1.0p63, DoubleConversion.ofLong(Long.MIN_VALUE), "-2^63");
    Random random = new Random(7);
    for (int i = 0; i < 20000; i++) {
      long v = random.nextLong() >> random.nextInt(64);
      same(reference(BigInteger.valueOf(v), 0), DoubleConversion.ofLong(v), Long.toString(v));
      same(DoubleConversion.ofLong(v), DoubleConversion.ofDecimal(BigInteger.valueOf(v), 0), Long.toString(v));
    }
  }

  @Test
  void decimalsByHand() {
    same(0.0, dec("0", 0), "0");
    same(0.0, dec("0", -1000), "0e1000");
    same(0.0, dec("0", Integer.MIN_VALUE), "0 at the lowest scale");
    same(1.0, dec("1", 0), "1");
    same(1.01, dec("101", 2), "1.01");
    same(-1.5, dec("-15", 1), "-1.5");
    same(0.1, dec("1", 1), "0.1");
    same(0.1, dec("1000000000000000000000000000000000000", 37), "0.1 with 37 digits");
    same(1e22, dec("1", -22), "1e22");
    same(1e23, dec("1", -23), "1e23");
    same(123456.789, dec("123456789", 3), "123456.789");
    same(0x1.0p53, dec("9007199254740993", 0), "2^53 + 1, tie to even");
    same(0x1.0000000000001p53, dec("90071992547409930000000000000000000001", 22), "just above the tie");
    same(0x1.0p53, dec("90071992547409929999999999999999999999", 22), "just below the tie");
    same(1e38, dec("99999999999999999999999999999999999999", 0), "38 nines");
    same(1e-38, dec("1", 38), "1e-38");
    // Around the top of the double range.
    same(Double.MAX_VALUE, dec("17976931348623157", -292), "the shortest spelling of the largest double");
    same(Double.MAX_VALUE, dec("179769313486231580793", -288), "just below the overflow tie");
    same(Double.POSITIVE_INFINITY, dec("179769313486231580794", -288), "just above the overflow tie");
    same(Double.NEGATIVE_INFINITY, dec("-179769313486231580794", -288), "the same, negative");
    same(Double.POSITIVE_INFINITY, dec("1", -309), "1e309");
    same(Double.POSITIVE_INFINITY, dec("1", -400), "1e400");
    same(Double.POSITIVE_INFINITY, dec("1", Integer.MIN_VALUE), "the lowest scale");
    same(Double.NEGATIVE_INFINITY, dec("-1", Integer.MIN_VALUE), "the lowest scale, negative");
    same(1e308, dec("1", -308), "1e308");
    // Around the bottom.
    same(Double.MIN_NORMAL, dec("22250738585072014", 324), "the smallest normal double");
    same(Double.MIN_VALUE, dec("49", 325), "4.9e-324, the smallest subnormal");
    same(Double.MIN_VALUE, dec("3", 324), "3e-324 rounds up to the smallest subnormal");
    same(0.0, dec("2", 324), "2e-324 rounds down to zero");
    same(-0.0, dec("-2", 324), "-2e-324 rounds to negative zero");
    same(0.0, dec("1", 400), "1e-400");
    same(0.0, dec("1", Integer.MAX_VALUE), "the highest scale");
    same(-0.0, dec("-1", Integer.MAX_VALUE), "the highest scale, negative");
    // Exactly half the smallest subnormal, 2^-1075, is a tie that goes to the even side: zero.
    BigDecimal halfMin = new BigDecimal(Double.MIN_VALUE).divide(new BigDecimal(2));
    same(0.0, DoubleConversion.ofDecimal(halfMin.unscaledValue(), halfMin.scale()), "2^-1075");
    BigDecimal aboveHalf = halfMin.add(halfMin.ulp());
    same(Double.MIN_VALUE, DoubleConversion.ofDecimal(aboveHalf.unscaledValue(), aboveHalf.scale()),
        "just above 2^-1075");
    // One and a half subnormals is a tie between 1 and 2 of them: the even one is 2.
    BigDecimal oneAndHalf = halfMin.multiply(new BigDecimal(3));
    same(2 * Double.MIN_VALUE, DoubleConversion.ofDecimal(oneAndHalf.unscaledValue(), oneAndHalf.scale()),
        "1.5 subnormals");
  }

  @Test
  void decimalsMatchAnIndependentReference() {
    Random random = new Random(42);
    for (int i = 0; i < 4000; i++) {
      BigInteger unscaled = new BigInteger(1 + random.nextInt(127), random);
      if (random.nextBoolean()) {
        unscaled = unscaled.negate();
      }
      int scale = random.nextInt(700) - 330;
      same(reference(unscaled, scale), DoubleConversion.ofDecimal(unscaled, scale),
          unscaled + " scale " + scale);
    }
  }

  @Test
  void everyDoubleSurvivesItsOwnExactDecimal() {
    Random random = new Random(3);
    for (int i = 0; i < 20000; i++) {
      double d = Double.longBitsToDouble(random.nextLong());
      if (Double.isNaN(d) || Double.isInfinite(d)) {
        continue;
      }
      BigDecimal exact = new BigDecimal(d);
      same(d == 0.0 ? 0.0 : d, DoubleConversion.ofDecimal(exact.unscaledValue(), exact.scale()),
          Double.toHexString(d));
      // Halfway to the next double is a tie, which goes to whichever has the even mantissa.
      double up = Math.nextUp(Math.abs(d));
      if (!Double.isInfinite(up)) {
        BigDecimal mid = new BigDecimal(Math.abs(d)).add(new BigDecimal(up)).divide(new BigDecimal(2));
        double even = (Double.doubleToLongBits(Math.abs(d)) & 1) == 0 ? Math.abs(d) : up;
        same(even, DoubleConversion.ofDecimal(mid.unscaledValue(), mid.scale()), "tie above " + d);
        BigDecimal nudged = mid.round(new MathContext(mid.precision() + 5, RoundingMode.UNNECESSARY))
            .add(mid.ulp().movePointLeft(3));
        same(up, DoubleConversion.ofDecimal(nudged.unscaledValue(), nudged.scale()), "above the tie");
      }
    }
  }
}
