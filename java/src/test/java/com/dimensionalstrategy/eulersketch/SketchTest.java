package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SketchTest {

  // ------------------------------------------------------------ mapping

  @Test
  void scalingFactorFromAccuracy() {
    assertEquals(16, EulerSketch.scalingFactorFor(0.01));
    assertEquals(1, EulerSketch.scalingFactorFor(0.16));
    assertEquals(1, EulerSketch.scalingFactorFor(0.5));
    assertEquals(2, EulerSketch.scalingFactorFor(0.08));
    assertEquals(160, EulerSketch.scalingFactorFor(0.001));
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(0.0));
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(1.0));
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(1e-9));
    // A level's own reported accuracy maps back to that level, for every allowed m, and the
    // accuracy falls strictly as m grows, so "the smallest m" is well defined.
    double previous = 1.0;
    for (int m = 1; m <= 32768; m++) {
      double a = new EulerSketch(m).relativeAccuracy();
      assertEquals(a, EulerSketch.accuracyOf(m));
      assertTrue(a < previous, "accuracy must fall strictly at m=" + m);
      previous = a;
      assertEquals(m, EulerSketch.scalingFactorFor(a));
      if (m > 1) {
        assertEquals(m, EulerSketch.scalingFactorFor(Math.nextUp(a)));
      }
      if (m < 32768) {
        assertEquals(m + 1, EulerSketch.scalingFactorFor(Math.nextDown(a)));
      }
    }
    final double finest = new EulerSketch(32768).relativeAccuracy();
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(Math.nextDown(finest)));
    assertThrows(IllegalArgumentException.class, () -> EulerSketch.scalingFactorFor(Double.MIN_VALUE));
    // The chosen m is at least as accurate as asked, and m − 1 is not.
    for (double a : new double[] {0.2, 0.05, 0.02, 0.01, 0.003, 0.001, 0.00001}) {
      int m = EulerSketch.scalingFactorFor(a);
      assertTrue(new EulerSketch(m).relativeAccuracy() <= a);
      if (m > 1) {
        assertTrue(new EulerSketch(m - 1).relativeAccuracy() > a);
      }
    }
  }

  @Test
  void scalingFactorBounds() {
    assertThrows(IllegalArgumentException.class, () -> new EulerSketch(0));
    assertThrows(IllegalArgumentException.class, () -> new EulerSketch(32769));
    assertEquals(32768, new EulerSketch(32768).scalingFactor());
  }

  @Test
  void ladderAcceptsOnlyPowersOfTwo() {
    for (int m = 1; m <= 32768; m *= 2) {
      assertEquals(m, new LadderEulerSketch(m).scalingFactor());
    }
    assertThrows(IllegalArgumentException.class, () -> new LadderEulerSketch(3));
    assertThrows(IllegalArgumentException.class, () -> new LadderEulerSketch(0));
    assertThrows(IllegalArgumentException.class, () -> new LadderEulerSketch(65536));
    assertEquals(16, LadderEulerSketch.forAccuracy(0.01).scalingFactor());
    assertEquals(256, LadderEulerSketch.forAccuracy(0.001).scalingFactor()); // 160 rounds up
    assertEquals(16, LadderEulerSketch.decode(Hex.bytes("01 00 10")).scalingFactor());
    assertThrows(IllegalArgumentException.class, () -> LadderEulerSketch.decode(Hex.bytes("01 00 03")));
  }

  @Test
  void nanAndInfinitiesAreSkipped() {
    EulerSketch s = new EulerSketch();
    s.add(Double.NaN);
    s.add(Double.POSITIVE_INFINITY);
    s.add(Double.NEGATIVE_INFINITY);
    assertTrue(s.isEmpty());
    assertFalse(s.quantile(0.5).isPresent());
  }

  @Test
  void zeroThreshold() {
    EulerSketch s = new EulerSketch(16);
    double t = StrictMath.exp(1.0 / 50.0) * Double.MIN_NORMAL;
    s.add(0.0);
    s.add(-0.0);
    s.add(Double.MIN_VALUE);
    s.add(-Double.MIN_NORMAL);
    s.add(t);
    s.add(-t);
    assertEquals(6, s.zeroCount);
    s.add(Math.nextUp(t));
    s.add(-Math.nextUp(t));
    assertEquals(6, s.zeroCount);
    assertEquals(1, s.positive.size());
    assertEquals(1, s.negative.size());
    assertEquals(0.0, s.quantile(0.5).getAsDouble());
  }

  @Test
  void indexIsFloorOfStrictLogTimesS() {
    Random rnd = new Random(1);
    for (int m : new int[] {1, 3, 16, 100, 32768}) {
      EulerSketch s = new EulerSketch(m);
      double scale = m * 3.125;
      for (int i = 0; i < 2000; i++) {
        double v = Double.longBitsToDouble(rnd.nextLong() & Long.MAX_VALUE);
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 1e-300) {
          continue;
        }
        assertEquals((int) Math.floor(StrictMath.log(v) * scale), s.index(v));
      }
    }
  }

  @Test
  void indexRangeMatchesTheSpec() {
    EulerSketch s = new EulerSketch(16);
    assertEquals(-35420, s.minIndex());
    assertEquals(35489, s.maxIndex());
    for (int m : new int[] {1, 2, 3, 16, 17, 1000, 32768}) {
      EulerSketch t = new EulerSketch(m);
      assertEquals(t.maxIndex(), t.index(Double.MAX_VALUE));
      // A value added directly never maps below lo + 1.
      double threshold = StrictMath.exp(1.0 / (m * 3.125)) * Double.MIN_NORMAL;
      assertTrue(t.index(Math.nextUp(threshold)) >= t.minIndex() + 1);
      // Folding to any coarser factor stays inside the coarser range.
      for (int k = 2; k <= m; k++) {
        if (m % k == 0) {
          EulerSketch coarse = new EulerSketch(m / k);
          assertTrue(Math.floorDiv(t.minIndex(), k) >= coarse.minIndex());
          assertTrue(Math.floorDiv(t.maxIndex(), k) <= coarse.maxIndex());
        }
      }
    }
  }

  @Test
  void reportedValuesAreCappedAtTheLargestFiniteDouble() {
    int capped = 0;
    for (int m = 1; m <= 32768; m = m < 64 ? m + 1 : m * 2) {
      EulerSketch s = new EulerSketch(m);
      s.add(Double.MAX_VALUE);
      s.add(-Double.MAX_VALUE);
      double top = s.quantile(1.0).getAsDouble();
      assertTrue(top <= Double.MAX_VALUE && top >= Double.MAX_VALUE * (1 - s.relativeAccuracy()));
      assertEquals(-top, s.quantile(0.0).getAsDouble());
      double raw = StrictMath.exp((double) s.maxIndex() / (m * 3.125)) * ((2.0 * g(m)) / (g(m) + 1.0));
      if (Double.isInfinite(raw)) {
        capped++;
        assertEquals(Double.MAX_VALUE, top);
      } else {
        assertEquals(raw, top);
      }
    }
    assertTrue(capped > 0);
    // The spec names m = 16 as one of the factors whose top bucket overflows.
    assertEquals(Double.MAX_VALUE, new EulerSketch(16).value(35489));
  }

  private static double g(int m) {
    return StrictMath.exp(1.0 / (m * 3.125));
  }

  @Test
  void extremeDoublesStayInRange() {
    EulerSketch s = new EulerSketch(32768);
    s.add(Double.MAX_VALUE);
    s.add(-Double.MAX_VALUE);
    s.add(Math.nextUp(StrictMath.exp(1.0 / 102400.0) * Double.MIN_NORMAL));
    assertEquals(3, s.count());
    assertArrayEquals(s.encode(), EulerSketch.decode(s.encode()).encode());
  }

  // ------------------------------------------------------------ quantiles

  @Test
  void quantileArgumentChecks() {
    EulerSketch s = new EulerSketch();
    assertThrows(IllegalArgumentException.class, () -> s.quantile(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> s.quantile(-0.01));
    assertThrows(IllegalArgumentException.class, () -> s.quantile(1.01));
    assertFalse(s.quantile(0.0).isPresent());
    // An invalid q is an error even on an empty sketch, and -0 is a valid 0.
    assertFalse(s.quantile(-0.0).isPresent());
    s.add(1.0);
    assertThrows(IllegalArgumentException.class, () -> s.quantile(Math.nextUp(1.0)));
    assertTrue(s.quantile(-0.0).isPresent());
  }

  @Test
  void quantilesAreWithinTheRelativeAccuracy() {
    Random rnd = new Random(3);
    for (int m : new int[] {1, 4, 16, 64, 1000}) {
      EulerSketch s = new EulerSketch(m);
      int n = 20_000;
      double[] values = new double[n];
      for (int i = 0; i < n; i++) {
        double v = Math.exp(rnd.nextGaussian() * 3);
        values[i] = rnd.nextInt(4) == 0 ? -v : v;
        s.add(values[i]);
      }
      Arrays.sort(values);
      double alpha = s.relativeAccuracy();
      for (double q : new double[] {0, 0.001, 0.01, 0.25, 0.5, 0.75, 0.99, 0.999, 1}) {
        double exact = values[(int) Math.floor(q * (n - 1))];
        double got = s.quantile(q).getAsDouble();
        assertTrue(
            Math.abs(got - exact) <= alpha * Math.abs(exact) * (1 + 1e-9),
            () -> "m=" + s.scalingFactor() + " q=" + q + " exact=" + exact + " got=" + got);
      }
    }
  }

  @Test
  void walkOrderIsNegativeThenZeroThenPositive() {
    EulerSketch s = new EulerSketch(16);
    s.add(-100);
    s.add(-1);
    s.add(0);
    s.add(1);
    s.add(100);
    assertEquals(-s.value(s.index(100)), s.quantile(0).getAsDouble());
    assertEquals(-s.value(0), s.quantile(0.25).getAsDouble());
    assertEquals(0.0, s.quantile(0.5).getAsDouble());
    assertEquals(s.value(0), s.quantile(0.75).getAsDouble());
    assertEquals(s.value(s.index(100)), s.quantile(1).getAsDouble());
  }

  @Test
  void hugeTotalsFallBackToTheLastBucket() {
    // N − 1 = 2^54 + 2 is exact as a double, but the running total 2^54 + 3 rounds down to it,
    // so no bucket ever exceeds the rank at q = 1.
    EulerSketch s = new EulerSketch(16);
    s.add(1.0, (1L << 54) + 2);
    s.add(1000.0, 1);
    assertEquals(s.value(s.index(1000.0)), s.quantile(1.0).getAsDouble());
  }

  /** Both walks, compared bit for bit at one rank. */
  private static void assertWalksAgree(EulerSketch s, double rank) {
    double up = s.walkUp(rank);
    double down = s.walkDown(rank);
    assertEquals(
        Double.doubleToRawLongBits(up),
        Double.doubleToRawLongBits(down),
        () -> "rank " + rank + " of " + s.count() + ": up " + up + ", down " + down);
  }

  /** Every rank that could matter for a sketch: each running total and its neighbours. */
  private static void assertWalksAgreeEverywhere(EulerSketch s) {
    long n = s.count();
    java.util.List<Long> totals = new java.util.ArrayList<>();
    long running = 0;
    int[] neg = s.negative.sortedKeys();
    for (int j = neg.length - 1; j >= 0; j--) {
      totals.add(running += s.negative.get(neg[j]));
    }
    if (s.zeroCount > 0) {
      totals.add(running += s.zeroCount);
    }
    for (int k : s.positive.sortedKeys()) {
      totals.add(running += s.positive.get(k));
    }
    assertEquals(n, running);
    double top = (double) (n - 1);
    for (long c : totals) {
      for (long delta = -2; delta <= 2; delta++) {
        double r = (double) (c + delta);
        for (double rank : new double[] {Math.nextDown(r), r, Math.nextUp(r), r - 0.5, r + 0.5}) {
          if (rank >= 0 && rank <= top) {
            assertWalksAgree(s, rank);
          }
        }
      }
    }
    for (double q : new double[] {0, Double.MIN_VALUE, 0.001, 0.25, 0.5, Math.nextUp(0.5), 0.75,
        0.9, 0.99, 0.999, Math.nextDown(1.0), 1}) {
      assertWalksAgree(s, q * top);
      // The public method must match the spec's upward walk whichever way it goes.
      assertEquals(
          Double.doubleToRawLongBits(s.walkUp(q * top)),
          Double.doubleToRawLongBits(s.quantile(q).getAsDouble()));
    }
    assertWalksAgree(s, -0.0);
  }

  @Test
  void topDownWalkSelectsTheSameBucketOnRandomSketches() {
    Random rnd = new Random(11);
    for (int round = 0; round < 400; round++) {
      EulerSketch s = new EulerSketch(1 << rnd.nextInt(8));
      int n = 1 + rnd.nextInt(60);
      int shape = rnd.nextInt(5); // all signs, positive only, negative only, zero-heavy, ties
      for (int i = 0; i < n; i++) {
        double v = Math.exp(rnd.nextGaussian() * (shape == 4 ? 0.02 : 2));
        long times = rnd.nextInt(4) == 0 ? 1 + rnd.nextInt(1000) : 1;
        switch (shape) {
          case 1: s.add(v, times); break;
          case 2: s.add(-v, times); break;
          case 3: s.add(rnd.nextInt(3) == 0 ? v : 0.0, times); break;
          default: s.add(rnd.nextInt(3) == 0 ? -v : rnd.nextInt(8) == 0 ? 0.0 : v, times);
        }
      }
      assertWalksAgreeEverywhere(s);
    }
  }

  @Test
  void topDownWalkSelectsTheSameBucketOnSmallShapes() {
    EulerSketch one = new EulerSketch();
    one.add(42.0);
    assertWalksAgreeEverywhere(one);
    EulerSketch zeros = new EulerSketch();
    zeros.add(0.0, 5);
    assertWalksAgreeEverywhere(zeros);
    EulerSketch negatives = new EulerSketch();
    negatives.add(-1.0);
    negatives.add(-100.0, 3);
    assertWalksAgreeEverywhere(negatives);
    EulerSketch mixed = new EulerSketch();
    for (double v : new double[] {-100, -1, 0, 1, 100}) {
      mixed.add(v);
    }
    assertWalksAgreeEverywhere(mixed);
    assertWalksAgreeEverywhere(WorkedExampleTest.build());
  }

  @Test
  void topDownWalkSelectsTheSameBucketWhenTotalsExceedDoublePrecision() {
    // Above 2^53 neighbouring totals round to the same double, and at the far end no bucket
    // exceeds the rank at all, so the upward walk falls back to its last bucket.
    long[][] shapes = {
      {(1L << 54) + 2, 1},
      {1, (1L << 54) + 2},
      {(1L << 53) + 1, 1, 1, 1},
      {1, 1, (1L << 53), 1, 1},
      {(1L << 55) - 1, (1L << 55) + 1, 3},
      {(1L << 56) - 1, (1L << 56) - 1, (1L << 56) - 1, 1, 2, 3},
    };
    for (long[] counts : shapes) {
      for (int layout = 0; layout < 3; layout++) {
        EulerSketch s = new EulerSketch();
        for (int i = 0; i < counts.length; i++) {
          double v = Math.scalb(1.0, i);
          // layout 0: all positive; 1: all negative; 2: negative, then zero, then positive
          if (layout == 0) {
            s.add(v, counts[i]);
          } else if (layout == 1) {
            s.add(-v, counts[i]);
          } else {
            s.add(i == 0 ? -v : i == 1 ? 0.0 : v, counts[i]);
          }
        }
        assertWalksAgreeEverywhere(s);
      }
    }
    // The largest total, 2^63 − 1.
    EulerSketch full = new EulerSketch();
    for (int i = 0; i < 128; i++) {
      full.add(i % 2 == 0 ? Math.scalb(1.0, i) : -Math.scalb(1.0, i), (1L << 56) - 1);
    }
    full.add(0.0, 127);
    assertEquals(Long.MAX_VALUE, full.count());
    assertWalksAgreeEverywhere(full);
  }

  @Test
  void highQuantilesStopWithoutTouchingTheNegativeStore() {
    // q above 0.5 walks from the top; q of 0.5 or less walks from the bottom.
    EulerSketch s = new EulerSketch();
    for (int i = 1; i <= 100; i++) {
      s.add(i);
      s.add(-i);
    }
    assertEquals(s.value(s.index(100)), s.quantile(1.0).getAsDouble());
    assertEquals(-s.value(s.index(100)), s.quantile(0.0).getAsDouble());
    assertEquals(s.walkUp(0.9 * 199), s.quantile(0.9).getAsDouble());
  }

  // ------------------------------------------------------------ merging

  private static double[] randomValues(Random rnd, int n) {
    double[] out = new double[n];
    for (int i = 0; i < n; i++) {
      double v = Math.exp(rnd.nextGaussian() * 4);
      int kind = rnd.nextInt(8);
      out[i] = kind == 0 ? -v : kind == 1 ? 0.0 : v;
    }
    return out;
  }

  private static EulerSketch of(int m, double[] values, int from, int to) {
    EulerSketch s = new EulerSketch(m);
    for (int i = from; i < to; i++) {
      s.add(values[i]);
    }
    return s;
  }

  @Test
  void mergeWithEqualFactorsMatchesOneSketch() {
    Random rnd = new Random(5);
    double[] values = randomValues(rnd, 5000);
    byte[] whole = of(16, values, 0, 5000).encode();
    EulerSketch a = of(16, values, 0, 1234);
    EulerSketch b = of(16, values, 1234, 5000);
    EulerSketch ab = a.copy();
    ab.merge(b);
    EulerSketch ba = b.copy();
    ba.merge(a);
    assertArrayEquals(whole, ab.encode());
    assertArrayEquals(whole, ba.encode());
    assertEquals(1234, a.count()); // the copies were merged, not the originals
  }

  @Test
  void mergeAcrossLadderLevelsMatchesTheCoarserSketch() {
    Random rnd = new Random(6);
    double[] values = randomValues(rnd, 5000);
    for (int coarse : new int[] {1, 4, 16}) {
      for (int fine : new int[] {coarse * 2, coarse * 8, coarse * 64}) {
        byte[] whole = of(coarse, values, 0, 5000).encode();
        EulerSketch c = of(coarse, values, 0, 2000);
        EulerSketch f = of(fine, values, 2000, 5000);

        EulerSketch intoCoarse = c.copy();
        intoCoarse.merge(f);
        assertEquals(coarse, intoCoarse.scalingFactor());
        assertArrayEquals(whole, intoCoarse.encode());

        EulerSketch intoFine = f.copy();
        intoFine.merge(c);
        assertEquals(coarse, intoFine.scalingFactor());
        assertEquals(new EulerSketch(coarse).relativeAccuracy(), intoFine.relativeAccuracy());
        assertArrayEquals(whole, intoFine.encode());
        assertEquals(fine, f.scalingFactor());
      }
    }
  }

  @Test
  void mergeIsAssociativeAcrossFactors() {
    Random rnd = new Random(8);
    double[] values = randomValues(rnd, 3000);
    EulerSketch a = of(48, values, 0, 1000);
    EulerSketch b = of(12, values, 1000, 2000);
    EulerSketch c = of(6, values, 2000, 3000);

    EulerSketch left = a.copy();
    left.merge(b);
    left.merge(c);
    EulerSketch bc = b.copy();
    bc.merge(c);
    EulerSketch right = a.copy();
    right.merge(bc);
    assertEquals(6, left.scalingFactor());
    assertArrayEquals(left.encode(), right.encode());
  }

  @Test
  void foldingRoundsTowardMinusInfinity() {
    EulerSketch fine = new EulerSketch(32);
    fine.positive.add(-1, 1);
    fine.positive.add(-2, 1);
    fine.positive.add(-3, 1);
    fine.positive.add(3, 1);
    fine.total = 4;
    EulerSketch coarse = new EulerSketch(16);
    coarse.merge(fine);
    assertEquals(2, coarse.positive.get(-1)); // −1 and −2
    assertEquals(1, coarse.positive.get(-2)); // −3
    assertEquals(1, coarse.positive.get(1)); // 3
  }

  @Test
  void mergeRejectsFactorsThatDoNotDivide() {
    EulerSketch a = new EulerSketch(16);
    assertThrows(IllegalArgumentException.class, () -> a.merge(new EulerSketch(24)));
    assertThrows(IllegalArgumentException.class, () -> a.merge(new EulerSketch(3)));
    a.merge(new EulerSketch(48));
    assertEquals(16, a.scalingFactor());
  }

  @Test
  void mergeWithItselfDoublesEveryCount() {
    EulerSketch s = WorkedExampleTest.build();
    s.merge(s);
    assertEquals(20, s.count());
    assertEquals(8, s.positive.get(0));
    assertEquals(2, s.zeroCount);
  }

  @Test
  void ladderSketchesStayOnTheLadder() {
    LadderEulerSketch a = new LadderEulerSketch(64);
    a.add(3.0);
    LadderEulerSketch b = new LadderEulerSketch(4);
    b.add(3.0);
    a.merge(b);
    assertEquals(4, a.scalingFactor());
    assertEquals(2, a.count());
    assertEquals(4, a.copy().scalingFactor());
  }

  // ------------------------------------------------------------ limits

  @Test
  void countLimits() {
    long max = (1L << 56) - 1;
    EulerSketch s = new EulerSketch();
    s.add(1.0, max);
    assertThrows(ArithmeticException.class, () -> s.add(1.0));
    assertEquals(max, s.count());
    s.add(0.0, max);
    assertThrows(ArithmeticException.class, () -> s.add(0.0));
    assertThrows(IllegalArgumentException.class, () -> s.add(1.0, 0));

    EulerSketch other = new EulerSketch();
    other.add(5.0, 7);
    other.add(1.0, 1);
    byte[] before = s.encode();
    assertThrows(ArithmeticException.class, () -> s.merge(other));
    assertArrayEquals(before, s.encode()); // a failed merge changes nothing
  }

  @Test
  void mergeFailsWhenFoldingOverflowsABucket() {
    long max = (1L << 56) - 1;
    EulerSketch fine = new EulerSketch(32);
    fine.positive.add(0, max);
    fine.positive.add(1, 1);
    fine.total = max + 1;
    byte[] before = fine.encode();
    assertThrows(ArithmeticException.class, () -> fine.merge(new EulerSketch(16)));
    assertArrayEquals(before, fine.encode());
    assertEquals(32, fine.scalingFactor());
    assertThrows(ArithmeticException.class, () -> new EulerSketch(16).merge(fine));
  }

  @Test
  void totalLimit() {
    EulerSketch s = new EulerSketch();
    for (int i = 0; i < 128; i++) {
      s.add(Math.exp(i), (1L << 56) - 1);
    }
    assertEquals(Long.MAX_VALUE - 127, s.count());
    s.add(0.0, 127);
    assertThrows(ArithmeticException.class, () -> s.add(-1.0));
    EulerSketch one = new EulerSketch();
    one.add(-1.0);
    assertThrows(ArithmeticException.class, () -> s.merge(one));
    assertEquals(Long.MAX_VALUE, s.count());
  }
}
