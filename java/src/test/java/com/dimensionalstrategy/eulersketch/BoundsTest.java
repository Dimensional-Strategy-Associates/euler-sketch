package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BoundsTest {

  private static EulerSketch of(int m, double... values) {
    EulerSketch sketch = new EulerSketch(m);
    for (double v : values) {
      sketch.add(v);
    }
    return sketch;
  }

  /** Values of both signs over many magnitudes, with zeros and repeats. */
  private static double[] mixed(Random random, int n) {
    double[] out = new double[n];
    for (int i = 0; i < n; i++) {
      int kind = random.nextInt(10);
      if (kind == 0) {
        out[i] = 0.0;
      } else if (kind == 1) {
        out[i] = random.nextInt(5) - 2;
      } else {
        double v = Math.exp(random.nextGaussian() * 3.0);
        out[i] = kind < 5 ? -v : v;
      }
    }
    return out;
  }

  // ------------------------------------------------------------ rank bounds

  @Test
  void rankBoundsOfSmallSketch() {
    EulerSketch sketch = of(16, 1.0, 2.0, 2.0, 3.0);
    RankBounds two = sketch.rankBounds(2.0).get();
    assertEquals(0.25, two.lower());
    assertEquals(0.75, two.upper());
    // No bucket at 1.5: the bounds meet.
    assertEquals(new RankBounds(0.25, 0.25), sketch.rankBounds(1.5).get());
    assertEquals(new RankBounds(0.0, 0.0), sketch.rankBounds(0.5).get());
    assertEquals(new RankBounds(0.0, 0.0), sketch.rankBounds(-7.0).get());
    assertEquals(new RankBounds(0.0, 0.0), sketch.rankBounds(0.0).get());
    assertEquals(new RankBounds(1.0, 1.0), sketch.rankBounds(100.0).get());
    assertEquals(new RankBounds(0.0, 0.0), sketch.rankBounds(Double.NEGATIVE_INFINITY).get());
    assertEquals(new RankBounds(1.0, 1.0), sketch.rankBounds(Double.POSITIVE_INFINITY).get());
    assertEquals(new RankBounds(0.75, 1.0), sketch.rankBounds(3.0).get());
  }

  @Test
  void rankBoundsRoundOutward() {
    EulerSketch sketch = of(16, -5.0, 0.0, 7.0);
    RankBounds zero = sketch.rankBounds(0.0).get();
    assertEquals(0x1.5555555555555p-2, zero.lower()); // 1/3 rounded down
    assertEquals(0x1.5555555555556p-1, zero.upper()); // 2/3 rounded up
    RankBounds negative = sketch.rankBounds(-5.0).get();
    assertEquals(0.0, negative.lower());
    assertEquals(0x1.5555555555556p-2, negative.upper()); // 1/3 rounded up
  }

  @Test
  void rankBoundsEmptyAndNaN() {
    EulerSketch empty = new EulerSketch();
    assertFalse(empty.rankBounds(1.0).isPresent());
    assertFalse(empty.rankBounds(Double.POSITIVE_INFINITY).isPresent());
    assertThrows(IllegalArgumentException.class, () -> empty.rankBounds(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> of(16, 1.0).rankBounds(Double.NaN));
  }

  @Test
  void rankAndCountBoundsHoldTheTruth() {
    Random random = new Random(11L);
    for (int m : new int[] {1, 16, 100, 32768}) {
      double[] values = mixed(random, 400);
      EulerSketch sketch = of(m, values);
      double[] probes = mixed(random, 200);
      for (int p = 0; p < probes.length; p++) {
        double x = p % 3 == 0 ? values[p] : probes[p];
        long atOrBelow = 0;
        long below = 0;
        for (double v : values) {
          if (v <= x) {
            atOrBelow++;
          }
          if (v < x) {
            below++;
          }
        }
        CountBounds counts = sketch.countBetweenBounds(Double.NEGATIVE_INFINITY, x);
        assertTrue(counts.lower() <= below && atOrBelow <= counts.upper(), "m=" + m + " x=" + x);
        RankBounds ranks = sketch.rankBounds(x).get();
        assertTrue(ranks.lower() <= (double) counts.lower() / values.length);
        assertTrue(ranks.upper() >= (double) counts.upper() / values.length);
        assertTrue(ranks.lower() >= 0.0 && ranks.upper() <= 1.0 && ranks.lower() <= ranks.upper());

        double y = probes[(p + 1) % probes.length];
        double low = Math.min(x, y);
        double high = Math.max(x, y);
        long between = 0;
        for (double v : values) {
          if (low < v && v <= high) {
            between++;
          }
        }
        CountBounds range = sketch.countBetweenBounds(low, high);
        assertTrue(range.lower() <= between && between <= range.upper(), low + " to " + high);
        assertTrue(range.upper() <= values.length);
        // The count above x is the count between x and +infinity.
        CountBounds above = sketch.countBetweenBounds(x, Double.POSITIVE_INFINITY);
        assertTrue(above.lower() <= values.length - atOrBelow);
        assertTrue(values.length - atOrBelow <= above.upper());
      }
    }
  }

  // ------------------------------------------------------------ count between

  @Test
  void countBetweenSmallSketch() {
    EulerSketch sketch = of(16, -3.0, -3.0, 0.0, 1.0, 2.0, 2.0, 3.0);
    assertEquals(new CountBounds(0, 0), sketch.countBetweenBounds(2.0, 2.0));
    // Same bucket, different values.
    assertEquals(new CountBounds(0, 2), sketch.countBetweenBounds(2.0, Math.nextUp(2.0)));
    assertEquals(new CountBounds(0, 1), sketch.countBetweenBounds(-0.0, Double.MIN_VALUE));
    assertEquals(new CountBounds(0, 0), sketch.countBetweenBounds(-0.0, 0.0));
    // 1 < v <= 3: the 2s for certain, the 1 and the 3 perhaps.
    assertEquals(new CountBounds(2, 4), sketch.countBetweenBounds(1.0, 3.0));
    assertEquals(new CountBounds(7, 7),
        sketch.countBetweenBounds(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY));
    assertEquals(new CountBounds(0, 0),
        sketch.countBetweenBounds(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY));
    assertEquals(new CountBounds(2, 3), sketch.countBetweenBounds(Double.NEGATIVE_INFINITY, 0.0));
    assertEquals(new CountBounds(0, 2), sketch.countBetweenBounds(Double.NEGATIVE_INFINITY, -3.0));
    assertEquals(new CountBounds(1, 3), sketch.countBetweenBounds(-3.0, 0.5));
    assertEquals(new CountBounds(4, 5), sketch.countBetweenBounds(0.0, Double.POSITIVE_INFINITY));
    assertEquals(new CountBounds(2, 2), sketch.countBetweenBounds(1.5, 2.5));
    assertEquals(new CountBounds(0, 0), sketch.countBetweenBounds(10.0, 20.0));
    assertEquals(new CountBounds(0, 0), new EulerSketch().countBetweenBounds(1.0, 2.0));
  }

  @Test
  void countBetweenErrors() {
    EulerSketch sketch = of(16, 1.0);
    assertThrows(IllegalArgumentException.class, () -> sketch.countBetweenBounds(Double.NaN, 1.0));
    assertThrows(IllegalArgumentException.class, () -> sketch.countBetweenBounds(1.0, Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> sketch.countBetweenBounds(2.0, 1.0));
    assertThrows(IllegalArgumentException.class,
        () -> new EulerSketch().countBetweenBounds(Double.POSITIVE_INFINITY, 0.0));
  }

  // ------------------------------------------------------------ quantile with bounds

  @Test
  void quantileWithBoundsMatchesQuantile() {
    Random random = new Random(5L);
    for (int m : new int[] {1, 16, 4096}) {
      double[] values = mixed(random, 300);
      EulerSketch sketch = of(m, values);
      for (double q : new double[] {0.0, 0.01, 0.25, 0.5, 0.500001, 0.75, 0.99, 1.0}) {
        QuantileWithBounds r = sketch.quantileWithBounds(q).get();
        assertEquals(Double.doubleToLongBits(sketch.quantile(q).getAsDouble()),
            Double.doubleToLongBits(r.value()));
        assertTrue(r.valueLower() <= r.value() && r.value() <= r.valueUpper());
        assertTrue(r.rankLower() < r.rankUpper());
        // The bucket's rank bounds are the rank bounds of the value it reports.
        RankBounds ranks = sketch.rankBounds(r.value()).get();
        assertEquals(ranks.lower(), r.rankLower());
        assertEquals(ranks.upper(), r.rankUpper());
      }
    }
    assertFalse(new EulerSketch().quantileWithBounds(0.5).isPresent());
    assertThrows(IllegalArgumentException.class, () -> new EulerSketch().quantileWithBounds(1.5));
    assertThrows(IllegalArgumentException.class, () -> of(16, 1.0).quantileWithBounds(Double.NaN));
  }

  @Test
  void valueBoundsHoldEveryValueOfTheBucket() {
    Random random = new Random(99L);
    for (int m : new int[] {1, 2, 16, 21, 1024, 32768}) {
      for (int i = 0; i < 4000; i++) {
        double v;
        switch (i % 5) {
          case 0:
            v = Double.longBitsToDouble(random.nextLong() & 0x7fffffffffffffffL);
            break;
          case 1:
            // On or beside a computed bucket edge, where rounding matters most.
            double edge = StrictMath.exp((random.nextInt(2000) - 1000) / (m * 3.125));
            v = i % 2 == 0 ? Math.nextDown(edge) : i % 3 == 0 ? Math.nextUp(edge) : edge;
            break;
          case 2:
            v = Double.MAX_VALUE * random.nextDouble();
            break;
          case 3:
            v = Double.MIN_NORMAL * (1.0 + 4.0 * random.nextDouble());
            break;
          default:
            v = Math.exp(random.nextGaussian() * 20.0);
            break;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) {
          continue;
        }
        if (random.nextBoolean()) {
          v = -v;
        }
        QuantileWithBounds r = of(m, v).quantileWithBounds(0.5).get();
        assertTrue(r.valueLower() <= v && v <= r.valueUpper(),
            "m=" + m + " v=" + Double.toHexString(v) + " not in " + r);
        assertTrue(r.valueLower() <= r.value() && r.value() <= r.valueUpper());
        assertEquals(0.0, r.rankLower());
        assertEquals(1.0, r.rankUpper());
      }
      for (double v : new double[] {Double.MAX_VALUE, -Double.MAX_VALUE, Double.MIN_VALUE, 0.0, -0.0,
          Double.MIN_NORMAL, Math.nextUp(Double.MIN_NORMAL)}) {
        QuantileWithBounds r = of(m, v).quantileWithBounds(0.5).get();
        assertTrue(r.valueLower() <= v && v <= r.valueUpper(), "m=" + m + " v=" + v);
        assertFalse(Double.isInfinite(r.valueLower()) || Double.isInfinite(r.valueUpper()));
      }
    }
  }

  @Test
  void zeroBucketBounds() {
    EulerSketch sketch = of(16, 0.0, 0.0, 5.0);
    QuantileWithBounds r = sketch.quantileWithBounds(0.0).get();
    double t = StrictMath.exp(1.0 / 50.0) * Double.MIN_NORMAL;
    assertEquals(0.0, r.value());
    assertEquals(-t, r.valueLower());
    assertEquals(t, r.valueUpper());
    assertEquals(0.0, r.rankLower());
    assertEquals(0x1.5555555555556p-1, r.rankUpper());
  }

  // ------------------------------------------------------------ sum and mean

  /** The exact sum of count × v̂ over a sketch built one value at a time. */
  private static BigDecimal estimateOf(int m, double[] values) {
    BigDecimal sum = BigDecimal.ZERO;
    for (double v : values) {
      sum = sum.add(new BigDecimal(of(m, v).quantile(0.5).getAsDouble()));
    }
    return sum;
  }

  @Test
  void sumIsTheExactSumRoundedOnce() {
    Random random = new Random(3L);
    for (int m : new int[] {1, 16, 2048}) {
      double[] values = mixed(random, 500);
      EulerSketch sketch = of(m, values);
      BigDecimal exact = estimateOf(m, values);
      assertEquals(exact.doubleValue(), sketch.sum().getAsDouble());
      BigInteger scaled = exact.multiply(new BigDecimal(BigInteger.ONE.shiftLeft(1074))).toBigIntegerExact();
      assertEquals(
          ExactMath.ratio(scaled, BigInteger.valueOf(values.length), -1074, ExactMath.NEAREST),
          sketch.mean().getAsDouble());
      assertEquals(sketch.sum().getAsDouble(), sketch.sumWithBounds().get().value());
      assertEquals(sketch.mean().getAsDouble(), sketch.meanWithBounds().get().value());
    }
  }

  @Test
  void columnOfOnesSumsAlphaHigh() {
    EulerSketch sketch = new EulerSketch(16);
    sketch.add(1.0, 1000);
    double c = sketch.quantile(0.5).getAsDouble();
    assertEquals(1000.0 * c, sketch.sum().getAsDouble(), 1e-10);
    assertEquals(c, sketch.mean().getAsDouble());
    assertEquals(1.0 + sketch.relativeAccuracy(), sketch.mean().getAsDouble(), 1e-15);
    ValueWithBounds bounds = sketch.sumWithBounds().get();
    assertTrue(bounds.lower() < 1000.0 && bounds.lower() > 999.9999);
    assertTrue(bounds.upper() > 1000.0 * c);
  }

  @Test
  void sumOfNothingAndOfZeros() {
    EulerSketch empty = new EulerSketch();
    assertFalse(empty.sum().isPresent());
    assertFalse(empty.mean().isPresent());
    assertFalse(empty.sumWithBounds().isPresent());
    assertFalse(empty.meanWithBounds().isPresent());

    EulerSketch zeros = of(16, 0.0, -0.0, 0.0);
    assertEquals(0L, Double.doubleToRawLongBits(zeros.sum().getAsDouble()));
    assertEquals(0L, Double.doubleToRawLongBits(zeros.mean().getAsDouble()));
    double t = StrictMath.exp(1.0 / 50.0) * Double.MIN_NORMAL;
    assertEquals(new ValueWithBounds(0.0, -3 * t, 3 * t), zeros.sumWithBounds().get());
    assertEquals(new ValueWithBounds(0.0, -t, t), zeros.meanWithBounds().get());

    // Positives and negatives that cancel exactly give +0.0.
    EulerSketch cancel = of(16, 5.0, -5.0);
    assertEquals(0L, Double.doubleToRawLongBits(cancel.sum().getAsDouble()));
    assertEquals(0L, Double.doubleToRawLongBits(cancel.mean().getAsDouble()));
    ValueWithBounds bounds = cancel.sumWithBounds().get();
    assertTrue(bounds.lower() < 0.0 && bounds.upper() > 0.0);
    assertEquals(-bounds.lower(), bounds.upper());
  }

  @Test
  void sumBoundsHoldTheTrueSum() {
    Random random = new Random(8L);
    for (int m : new int[] {1, 16, 300, 32768}) {
      for (int round = 0; round < 20; round++) {
        double[] values = mixed(random, 1 + random.nextInt(300));
        if (round % 4 == 0) {
          for (int i = 0; i < values.length; i++) {
            values[i] = Math.abs(values[i]);
          }
        }
        EulerSketch sketch = of(m, values);
        BigDecimal truth = BigDecimal.ZERO;
        for (double v : values) {
          truth = truth.add(new BigDecimal(v));
        }
        ValueWithBounds sum = sketch.sumWithBounds().get();
        assertTrue(new BigDecimal(sum.lower()).compareTo(truth) <= 0, "m=" + m + " lower");
        assertTrue(new BigDecimal(sum.upper()).compareTo(truth) >= 0, "m=" + m + " upper");
        assertTrue(sum.lower() <= sum.value() && sum.value() <= sum.upper());
        ValueWithBounds mean = sketch.meanWithBounds().get();
        BigDecimal n = BigDecimal.valueOf(values.length);
        assertTrue(new BigDecimal(mean.lower()).multiply(n).compareTo(truth) <= 0);
        assertTrue(new BigDecimal(mean.upper()).multiply(n).compareTo(truth) >= 0);
        assertTrue(mean.lower() <= mean.value() && mean.value() <= mean.upper());
        if (round % 4 == 0 && truth.signum() > 0) {
          // One sign: the bounds are about alpha either side.
          double alpha = sketch.relativeAccuracy();
          assertTrue(sum.upper() <= sum.value() * (1 + alpha) / (1 - alpha) * (1 + 1e-9));
          assertTrue(sum.lower() >= sum.value() * (1 - alpha) / (1 + alpha) * (1 - 1e-9));
        }
      }
    }
  }

  @Test
  void sumTooLargeIsAnError() {
    EulerSketch huge = new EulerSketch(16);
    huge.add(Double.MAX_VALUE, 3);
    assertThrows(ArithmeticException.class, huge::sum);
    assertThrows(ArithmeticException.class, huge::sumWithBounds);
    double top = huge.quantile(0.5).getAsDouble();
    assertEquals(top, huge.mean().getAsDouble());
    ValueWithBounds mean = huge.meanWithBounds().get();
    assertEquals(top, mean.value());
    assertEquals(Double.MAX_VALUE, mean.upper());
    assertTrue(mean.lower() < top);

    EulerSketch negative = new EulerSketch(16);
    negative.add(-Double.MAX_VALUE, 3);
    assertThrows(ArithmeticException.class, negative::sum);
    assertEquals(-top, negative.mean().getAsDouble());
    assertEquals(-Double.MAX_VALUE, negative.meanWithBounds().get().lower());

    // The value fits but its upper bound does not.
    EulerSketch edge = new EulerSketch(16);
    edge.add(Double.MAX_VALUE, 1);
    assertEquals(top, edge.sum().getAsDouble());
    assertEquals(Double.MAX_VALUE, edge.sumWithBounds().get().upper());
    int found = 0;
    for (int m = 1; m <= 40; m++) {
      EulerSketch two = new EulerSketch(m);
      two.add(Double.MAX_VALUE / 2, 2);
      double reported = two.quantile(0.5).getAsDouble();
      double upperEdge = two.quantileWithBounds(0.5).get().valueUpper();
      if (reported < Double.MAX_VALUE / 2 && upperEdge > Double.MAX_VALUE / 2) {
        found++;
        assertEquals(2 * reported, two.sum().getAsDouble());
        assertThrows(ArithmeticException.class, two::sumWithBounds);
        assertEquals(upperEdge, two.meanWithBounds().get().upper());
      }
    }
    assertTrue(found > 0);
    // Huge values of both signs cancel before any rounding.
    EulerSketch both = new EulerSketch(16);
    both.add(Double.MAX_VALUE, 5);
    both.add(-Double.MAX_VALUE, 5);
    assertEquals(0.0, both.sum().getAsDouble());
  }

  // ------------------------------------------------------------ subtract

  @Test
  void subtractUndoesMerge() {
    Random random = new Random(21L);
    for (int round = 0; round < 30; round++) {
      EulerSketch a = of(16, mixed(random, 200));
      EulerSketch b = of(16, mixed(random, 150));
      EulerSketch c = a.copy();
      c.merge(b);
      c.subtract(b);
      assertArrayEquals(a.encode(), c.encode());
      assertEquals(a.count(), c.count());
    }
  }

  @Test
  void subtractAcrossFactors() {
    Random random = new Random(22L);
    double[] valuesA = mixed(random, 200);
    double[] valuesB = mixed(random, 100);
    EulerSketch fine = of(64, valuesA);
    EulerSketch coarse = of(16, valuesB);
    EulerSketch merged = fine.copy();
    merged.merge(coarse);
    assertEquals(16, merged.scalingFactor());

    // Taking the coarse one out leaves the fine one folded to 16.
    EulerSketch left = merged.copy();
    left.subtract(coarse);
    assertArrayEquals(of(16, valuesA).encode(), left.encode());

    // Taking the fine one out of the coarse result folds the fine one first.
    EulerSketch right = merged.copy();
    right.subtract(fine);
    assertArrayEquals(coarse.encode(), right.encode());
    assertEquals(64, fine.scalingFactor());

    // A fine sketch drops to the coarser factor of what is taken out.
    EulerSketch both = of(64, valuesA);
    for (double v : valuesB) {
      both.add(v);
    }
    both.subtract(of(16));
    assertEquals(16, both.scalingFactor());
    EulerSketch expected = of(16, valuesA);
    for (double v : valuesB) {
      expected.add(v);
    }
    assertArrayEquals(expected.encode(), both.encode());
  }

  @Test
  void subtractEverythingGivesAnEmptySketch() {
    EulerSketch a = of(32, 1.0, -2.0, 0.0);
    a.subtract(of(32, 0.0, -2.0, 1.0));
    assertTrue(a.isEmpty());
    assertEquals(0, a.bucketCount());
    assertArrayEquals(new EulerSketch(32).encode(), a.encode());
    EulerSketch empty = new EulerSketch(8);
    empty.subtract(new EulerSketch(4));
    assertArrayEquals(new EulerSketch(4).encode(), empty.encode());
  }

  @Test
  void subtractErrorsLeaveTheSketchUnchanged() {
    EulerSketch a = of(16, 1.0, 1.0, 2.0, 0.0, -4.0);
    byte[] before = a.encode();
    assertThrows(ArithmeticException.class, () -> a.subtract(of(16, 1.0, 1.0, 1.0)));
    assertThrows(ArithmeticException.class, () -> a.subtract(of(16, 3.0)));
    assertThrows(ArithmeticException.class, () -> a.subtract(of(16, 0.0, 0.0)));
    assertThrows(ArithmeticException.class, () -> a.subtract(of(16, -4.0, -4.0)));
    assertThrows(ArithmeticException.class, () -> a.subtract(of(4, 1.0, 1.0, 2.0, 5.0)));
    assertThrows(IllegalArgumentException.class, () -> a.subtract(of(24, 1.0)));
    assertThrows(IllegalArgumentException.class, () -> a.subtract(new EulerSketch(24)));
    assertThrows(NullPointerException.class, () -> a.subtract(null));
    assertArrayEquals(before, a.encode());
    assertEquals(16, a.scalingFactor());
    assertEquals(5, a.count());
  }

  @Test
  void subtractKeepsALadderSketchOnTheLadder() {
    LadderEulerSketch a = LadderEulerSketch.ofAccuracyLevel(7);
    a.add(1.0);
    a.add(2.0);
    LadderEulerSketch b = LadderEulerSketch.ofAccuracyLevel(5);
    b.add(2.0);
    a.subtract(b);
    assertEquals(5, a.accuracyLevel().getAsInt());
    assertEquals(1, a.count());
  }
}
