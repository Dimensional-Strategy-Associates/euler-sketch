package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ExactMathTest {

  /** The sign of num × 2^exponent / den − d, computed in whole numbers. d must be finite. */
  private static int compare(BigInteger num, BigInteger den, int exponent, double d) {
    BigInteger left = num;
    BigInteger right = ExactMath.scaled(d).multiply(den);
    int shift = exponent + 1074;
    if (shift >= 0) {
      left = left.shiftLeft(shift);
    } else {
      right = right.shiftLeft(-shift);
    }
    return left.compareTo(right);
  }

  private static void check(BigInteger num, BigInteger den, int exponent) {
    String what = num + " / " + den + " x 2^" + exponent;
    double down = ExactMath.ratio(num, den, exponent, ExactMath.DOWN);
    double up = ExactMath.ratio(num, den, exponent, ExactMath.UP);
    double nearest = ExactMath.ratio(num, den, exponent, ExactMath.NEAREST);
    if (Double.isInfinite(down) || Double.isInfinite(up)) {
      // Too large in either direction: the exact magnitude is above the largest finite double.
      assertEquals(down, up, what);
      double limit = down > 0 ? Double.MAX_VALUE : -Double.MAX_VALUE;
      assertTrue(down > 0 ? compare(num, den, exponent, limit) > 0 : compare(num, den, exponent, limit) < 0, what);
      return;
    }
    assertTrue(compare(num, den, exponent, down) >= 0, what + " down");
    assertTrue(compare(num, den, exponent, up) <= 0, what + " up");
    if (compare(num, den, exponent, down) == 0) {
      assertEquals(Double.doubleToLongBits(down), Double.doubleToLongBits(up), what + " exact");
      assertEquals(Double.doubleToLongBits(down), Double.doubleToLongBits(nearest), what + " exact");
      return;
    }
    // Inexact: the two directed results are neighbours, and nearest is the closer of the two.
    assertTrue(Math.nextUp(down) == up, what + " neighbours");
    assertTrue(Double.doubleToRawLongBits(down) != Long.MIN_VALUE && Double.doubleToRawLongBits(up) != Long.MIN_VALUE, what + " no negative zero");
    if (Double.isInfinite(nearest)) {
      assertEquals(Double.MAX_VALUE, Math.abs(down > 0 ? down : up), what);
      return;
    }
    assertTrue(nearest == down || nearest == up, what + " nearest is a neighbour");
    // 2 × exact compared with down + up decides which neighbour is nearer.
    BigInteger sum = ExactMath.scaled(down).add(ExactMath.scaled(up)).multiply(den);
    BigInteger twice = num.shiftLeft(1);
    int shift = exponent + 1074;
    int side = shift >= 0 ? twice.shiftLeft(shift).compareTo(sum) : twice.compareTo(sum.shiftLeft(-shift));
    if (side < 0) {
      assertTrue(down == nearest, what + " nearer to down");
    } else if (side > 0) {
      assertTrue(up == nearest, what + " nearer to up");
    } else {
      assertEquals(0L, Double.doubleToRawLongBits(nearest) & 1L, what + " tie to even");
    }
    if (nearest == 0.0) {
      assertEquals(0L, Double.doubleToRawLongBits(nearest), what + " no negative zero");
    }
  }

  @Test
  void scaledIsExact() {
    assertEquals(BigInteger.ZERO, ExactMath.scaled(0.0));
    assertEquals(BigInteger.ONE, ExactMath.scaled(Double.MIN_VALUE));
    assertEquals(BigInteger.ONE.shiftLeft(1074), ExactMath.scaled(1.0));
    assertEquals(BigInteger.ONE.shiftLeft(1074).negate(), ExactMath.scaled(-1.0));
    assertEquals(BigInteger.valueOf(3).shiftLeft(1073), ExactMath.scaled(1.5));
    assertEquals(
        BigInteger.ONE.shiftLeft(53).subtract(BigInteger.ONE).shiftLeft(971 + 1074),
        ExactMath.scaled(Double.MAX_VALUE));
  }

  @Test
  void simpleRatios() {
    BigInteger one = BigInteger.ONE;
    BigInteger three = BigInteger.valueOf(3);
    assertEquals(0.0, ExactMath.ratio(BigInteger.ZERO, three, 0, ExactMath.DOWN));
    assertEquals(0.5, ExactMath.ratio(one, BigInteger.valueOf(2), 0, ExactMath.UP));
    assertEquals(0x1.5555555555555p-2, ExactMath.ratio(one, three, 0, ExactMath.NEAREST));
    assertEquals(0x1.5555555555555p-2, ExactMath.ratio(one, three, 0, ExactMath.DOWN));
    assertEquals(0x1.5555555555556p-2, ExactMath.ratio(one, three, 0, ExactMath.UP));
    assertEquals(-0x1.5555555555556p-2, ExactMath.ratio(one.negate(), three, 0, ExactMath.DOWN));
    assertEquals(-0x1.5555555555555p-2, ExactMath.ratio(one.negate(), three, 0, ExactMath.UP));
    // Below the smallest subnormal.
    assertEquals(0.0, ExactMath.ratio(one, three, -1074, ExactMath.DOWN));
    assertEquals(Double.MIN_VALUE, ExactMath.ratio(one, three, -1074, ExactMath.UP));
    assertEquals(0.0, ExactMath.ratio(one, three, -2000, ExactMath.NEAREST));
    assertEquals(Double.MIN_VALUE, ExactMath.ratio(one, three, -2000, ExactMath.UP));
    assertEquals(-Double.MIN_VALUE, ExactMath.ratio(one.negate(), three, -2000, ExactMath.DOWN));
    // Around the largest finite double.
    BigInteger max = ExactMath.scaled(Double.MAX_VALUE);
    assertEquals(Double.MAX_VALUE, ExactMath.ratio(max, one, -1074, ExactMath.DOWN));
    assertEquals(Double.MAX_VALUE, ExactMath.ratio(max, one, -1074, ExactMath.UP));
    BigInteger above = max.add(one);
    assertEquals(Double.MAX_VALUE, ExactMath.ratio(above, one, -1074, ExactMath.NEAREST));
    assertEquals(Double.POSITIVE_INFINITY, ExactMath.ratio(above, one, -1074, ExactMath.DOWN));
    assertEquals(Double.POSITIVE_INFINITY, ExactMath.ratio(above, one, -1074, ExactMath.UP));
    assertEquals(Double.NEGATIVE_INFINITY, ExactMath.ratio(above.negate(), one, -1074, ExactMath.UP));
    // 2^1024 − 2^970 is the first magnitude with no finite nearest double.
    BigInteger limit = one.shiftLeft(1024 + 1074).subtract(one.shiftLeft(970 + 1074));
    assertEquals(Double.POSITIVE_INFINITY, ExactMath.ratio(limit, one, -1074, ExactMath.NEAREST));
    assertEquals(Double.MAX_VALUE, ExactMath.ratio(limit.subtract(one), one, -1074, ExactMath.NEAREST));
  }

  @Test
  void randomRatiosRoundCorrectly() {
    Random random = new Random(20261208L);
    for (int i = 0; i < 20000; i++) {
      BigInteger num = new BigInteger(1 + random.nextInt(i % 7 == 0 ? 2200 : 200), random);
      if (random.nextBoolean()) {
        num = num.negate();
      }
      BigInteger den = new BigInteger(1 + random.nextInt(i % 5 == 0 ? 400 : 70), random).add(BigInteger.ONE);
      int exponent;
      switch (i % 4) {
        case 0:
          exponent = 0;
          break;
        case 1:
          exponent = -1074;
          break;
        case 2:
          // Land near the subnormal range.
          exponent = -1074 - num.bitLength() + den.bitLength() + random.nextInt(60);
          break;
        default:
          // Land near the largest finite double.
          exponent = 1024 - num.bitLength() + den.bitLength() - random.nextInt(4);
          break;
      }
      check(num, den, exponent);
    }
    // Exact ties and exact results.
    for (int i = 0; i < 2000; i++) {
      long mantissa = (1L << 53) | (random.nextLong() >>> 11);
      BigInteger num = BigInteger.valueOf(mantissa).shiftLeft(1).add(BigInteger.valueOf(i % 2));
      check(num, BigInteger.ONE, random.nextInt(200) - 100);
      check(num.multiply(BigInteger.valueOf(7)), BigInteger.valueOf(7), -1130 + random.nextInt(8));
    }
  }
}
