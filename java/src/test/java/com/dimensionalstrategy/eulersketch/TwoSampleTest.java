package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class TwoSampleTest {

  private static EulerSketch of(int m, double... values) {
    EulerSketch sketch = new EulerSketch(m);
    for (double v : values) {
      sketch.add(v);
    }
    return sketch;
  }

  // ------------------------------------------------------------ erfc

  @Test
  void erfcSpecialValues() {
    assertEquals(1.0, Erfc.erfc(0.0));
    assertEquals(1.0, Erfc.erfc(-0.0));
    assertEquals(0.0, Erfc.erfc(Double.POSITIVE_INFINITY));
    assertEquals(2.0, Erfc.erfc(Double.NEGATIVE_INFINITY));
    assertTrue(Double.isNaN(Erfc.erfc(Double.NaN)));
    assertEquals(0.0, Erfc.erfc(28.0));
    assertEquals(2.0, Erfc.erfc(-28.0));
    assertEquals(2.0, Erfc.erfc(-7.0));
    assertTrue(Erfc.erfc(27.0) > 0.0);
    // Vectors from fdlibm's s_erf.c built as C, one in each branch.
    assertEquals(0x1.c66b42bb6099ap-1, Erfc.erfc(0.1));
    assertEquals(0x1.eb02147ce245cp-2, Erfc.erfc(0.5));
    assertEquals(0x1.4226162fbddd5p-3, Erfc.erfc(1.0));
    assertEquals(0x1.328f5ec350e67p-8, Erfc.erfc(2.0));
    assertEquals(0x1.08ddd13bd35e7p-26, Erfc.erfc(4.0));
    assertEquals(0x1.1cca5ea24fb33p+0, Erfc.erfc(-0.1));
    assertEquals(0x1.d7bb3d3a08446p+0, Erfc.erfc(-1.0));
  }

  // ------------------------------------------------------------ Mann-Whitney

  @Test
  void mannWhitneyCompleteSeparation() {
    EulerSketch a = of(16, 1.0, 2.0, 3.0);
    EulerSketch b = of(16, 4.0, 5.0, 6.0);
    MannWhitneyResult r = a.mannWhitney(b).get();
    assertEquals(0.0, r.probability());
    assertEquals(0.0, r.probabilityLower());
    assertEquals(0.0, r.probabilityUpper());
    assertEquals(0.04953461343562674, r.pValue().getAsDouble(), 1e-15);
    MannWhitneyResult other = b.mannWhitney(a).get();
    assertEquals(1.0, other.probability());
    assertEquals(1.0, other.probabilityLower());
    assertEquals(1.0, other.probabilityUpper());
    assertEquals(r.pValue().getAsDouble(), other.pValue().getAsDouble());
  }

  @Test
  void mannWhitneyTies() {
    // A = {1, 2, 2}, B = {2, 3}: pairs A>B 0, ties 2, of 6.
    EulerSketch a = of(16, 1.0, 2.0, 2.0);
    EulerSketch b = of(16, 2.0, 3.0);
    MannWhitneyResult r = a.mannWhitney(b).get();
    assertEquals(0x1.5555555555555p-3, r.probability()); // 1/6
    assertEquals(0.0, r.probabilityLower());
    assertEquals(0x1.5555555555556p-2, r.probabilityUpper()); // 2/6 rounded up
    // z^2 = 3 (2 - 6)^2 x 5 x 4 / (6 x (125 - 5 - 24)) = 960 / 576.
    double x = Math.sqrt(960.0 / 576.0 / 2.0);
    assertEquals(Erfc.erfc(x), r.pValue().getAsDouble());
  }

  @Test
  void mannWhitneyOneBucketHasNoPValue() {
    EulerSketch a = of(16, 5.0, 5.0);
    EulerSketch b = of(16, 5.0, 5.0, 5.0);
    MannWhitneyResult r = a.mannWhitney(b).get();
    assertEquals(0.5, r.probability());
    assertEquals(0.0, r.probabilityLower());
    assertEquals(1.0, r.probabilityUpper());
    assertFalse(r.pValue().isPresent());
    // Identical sketches over more than one bucket: p is exactly 1.
    EulerSketch c = of(16, 1.0, 2.0, 3.0, -1.0, 0.0);
    MannWhitneyResult same = c.mannWhitney(c).get();
    assertEquals(0.5, same.probability());
    assertEquals(1.0, same.pValue().getAsDouble());
  }

  @Test
  void mannWhitneyEmptyAndErrors() {
    EulerSketch a = of(16, 1.0);
    assertFalse(a.mannWhitney(new EulerSketch(16)).isPresent());
    assertFalse(new EulerSketch(16).mannWhitney(a).isPresent());
    assertFalse(new EulerSketch(4).mannWhitney(new EulerSketch(16)).isPresent());
    assertThrows(IllegalArgumentException.class, () -> a.mannWhitney(of(24, 1.0)));
    assertThrows(IllegalArgumentException.class, () -> a.mannWhitney(new EulerSketch(24)));
    assertThrows(NullPointerException.class, () -> a.mannWhitney(null));
  }

  @Test
  void mannWhitneyAgreesWithPairCounting() {
    Random random = new Random(77L);
    for (int round = 0; round < 40; round++) {
      int m = new int[] {1, 4, 16}[round % 3];
      int nA = 1 + random.nextInt(60);
      int nB = 1 + random.nextInt(60);
      double[] valuesA = new double[nA];
      double[] valuesB = new double[nB];
      for (int i = 0; i < nA; i++) {
        valuesA[i] = sample(random, 0.2);
      }
      for (int i = 0; i < nB; i++) {
        valuesB[i] = sample(random, 0.0);
      }
      EulerSketch a = of(m, valuesA);
      EulerSketch b = of(m, valuesB);
      // Count pairs on the bucketed values: the reported value identifies the bucket.
      long wins = 0;
      long ties = 0;
      long rawWins = 0;
      long rawTies = 0;
      for (double x : valuesA) {
        double bx = of(m, x).quantile(0.5).getAsDouble();
        for (double y : valuesB) {
          double by = of(m, y).quantile(0.5).getAsDouble();
          if (bx > by) {
            wins++;
          } else if (bx == by) {
            ties++;
          }
          if (x > y) {
            rawWins++;
          } else if (x == y) {
            rawTies++;
          }
        }
      }
      MannWhitneyResult r = a.mannWhitney(b).get();
      double pairs = (double) nA * nB;
      assertEquals((wins + 0.5 * ties) / pairs, r.probability(), 1e-15);
      assertEquals(wins / pairs, r.probabilityLower(), 1e-15);
      assertEquals((wins + ties) / pairs, r.probabilityUpper(), 1e-15);
      double raw = (rawWins + 0.5 * rawTies) / pairs;
      assertTrue(r.probabilityLower() <= raw && raw <= r.probabilityUpper());
      // Swapping the sketches mirrors the probability and keeps the p-value.
      MannWhitneyResult swapped = b.mannWhitney(a).get();
      assertEquals(1.0 - r.probability(), swapped.probability(), 1e-15);
      assertEquals(r.pValue().isPresent(), swapped.pValue().isPresent());
      if (r.pValue().isPresent()) {
        assertEquals(r.pValue().getAsDouble(), swapped.pValue().getAsDouble());
        assertTrue(r.pValue().getAsDouble() >= 0.0 && r.pValue().getAsDouble() <= 1.0);
      }
    }
  }

  private static double sample(Random random, double shift) {
    int kind = random.nextInt(8);
    if (kind == 0) {
      return 0.0;
    }
    double v = Math.exp(random.nextGaussian() * 0.5 + shift);
    return kind == 1 ? -v : v;
  }

  @Test
  void mannWhitneyFoldsToTheCoarserFactor() {
    Random random = new Random(78L);
    double[] valuesA = new double[80];
    double[] valuesB = new double[90];
    for (int i = 0; i < valuesA.length; i++) {
      valuesA[i] = sample(random, 0.1);
    }
    for (int i = 0; i < valuesB.length; i++) {
      valuesB[i] = sample(random, 0.0);
    }
    EulerSketch fine = of(64, valuesA);
    byte[] before = fine.encode();
    MannWhitneyResult mixed = fine.mannWhitney(of(4, valuesB)).get();
    assertEquals(of(4, valuesA).mannWhitney(of(4, valuesB)).get(), mixed);
    assertEquals(of(4, valuesB).mannWhitney(of(4, valuesA)).get(), of(4, valuesB).mannWhitney(fine).get());
    assertArrayEquals(before, fine.encode());
    assertEquals(64, fine.scalingFactor());
  }

  @Test
  void mannWhitneyWithTheLargestCounts() {
    EulerSketch a = new EulerSketch(16);
    EulerSketch b = new EulerSketch(16);
    for (int i = 0; i < 127; i++) {
      a.add(Math.scalb(1.0, i), (1L << 56) - 1);
      b.add(Math.scalb(1.0, i + 1), (1L << 56) - 1);
    }
    MannWhitneyResult r = a.mannWhitney(b).get();
    assertTrue(r.probability() < 0.5 && r.probability() > 0.49);
    assertTrue(r.probabilityLower() < r.probability() && r.probability() < r.probabilityUpper());
    assertEquals(0.0, r.pValue().getAsDouble());
  }

  // ------------------------------------------------------------ threshold test

  @Test
  void thresholdTestSmallExample() {
    EulerSketch a = new EulerSketch(16);
    a.add(1.0, 70);
    a.add(10.0, 30);
    EulerSketch b = new EulerSketch(16);
    b.add(1.0, 110);
    b.add(10.0, 90);
    ThresholdTestResult r = a.thresholdTest(b, 5.0).get();
    assertEquals(0.3, r.shareA());
    assertEquals(0.45, r.shareB());
    assertEquals(0.012419330651552266, r.pValue().getAsDouble(), 1e-16);
    // The split is at the top of the threshold's bucket: 10's own bucket is not above.
    ThresholdTestResult atTen = a.thresholdTest(b, 10.0).get();
    assertEquals(0.0, atTen.shareA());
    assertEquals(0.0, atTen.shareB());
    assertFalse(atTen.pValue().isPresent());
    ThresholdTestResult below = a.thresholdTest(b, 0.0).get();
    assertEquals(1.0, below.shareA());
    assertEquals(1.0, below.shareB());
    assertFalse(below.pValue().isPresent());
    assertEquals(new ThresholdTestResult(1.0, 1.0, below.pValue()),
        a.thresholdTest(b, Double.NEGATIVE_INFINITY).get());
    assertEquals(new ThresholdTestResult(0.0, 0.0, below.pValue()),
        a.thresholdTest(b, Double.POSITIVE_INFINITY).get());
    // The same shares in both sketches: z is 0 and p is exactly 1.
    ThresholdTestResult same = a.thresholdTest(a, 5.0).get();
    assertEquals(1.0, same.pValue().getAsDouble());
  }

  @Test
  void thresholdTestAgreesWithCounting() {
    Random random = new Random(79L);
    for (int round = 0; round < 60; round++) {
      int m = new int[] {1, 16, 128}[round % 3];
      double[] valuesA = new double[20 + random.nextInt(200)];
      double[] valuesB = new double[20 + random.nextInt(200)];
      for (int i = 0; i < valuesA.length; i++) {
        valuesA[i] = sample(random, 0.3);
      }
      for (int i = 0; i < valuesB.length; i++) {
        valuesB[i] = sample(random, 0.0);
      }
      double threshold = round % 7 == 0 ? 0.0 : round % 5 == 0 ? -1.0 : sample(random, 0.0);
      EulerSketch a = of(m, valuesA);
      EulerSketch b = of(m, valuesB);
      // Values above the top of the threshold's bucket.
      double top = threshold == 0.0
          ? Double.MIN_NORMAL * 4
          : of(m, threshold).quantileWithBounds(0.5).get().valueUpper();
      long kA = 0;
      long kB = 0;
      for (double v : valuesA) {
        if (v > top) {
          kA++;
        }
      }
      for (double v : valuesB) {
        if (v > top) {
          kB++;
        }
      }
      ThresholdTestResult r = a.thresholdTest(b, threshold).get();
      double nA = valuesA.length;
      double nB = valuesB.length;
      assertEquals(kA / nA, r.shareA(), 1e-15);
      assertEquals(kB / nB, r.shareB(), 1e-15);
      double n = nA + nB;
      double k = kA + kB;
      if (k == 0 || k == n) {
        assertFalse(r.pValue().isPresent());
      } else {
        double z2 = n * Math.pow(kA * nB - kB * nA, 2) / (nA * nB * k * (n - k));
        assertEquals(Erfc.erfc(Math.sqrt(z2 / 2)), r.pValue().getAsDouble(), 1e-12);
        assertEquals(r.pValue().getAsDouble(), b.thresholdTest(a, threshold).get().pValue().getAsDouble());
      }
    }
  }

  @Test
  void thresholdTestEmptyErrorsAndFolding() {
    EulerSketch a = of(64, 1.0, 2.0, 3.0, 50.0);
    EulerSketch b = of(4, 1.0, 40.0, 60.0);
    assertFalse(a.thresholdTest(new EulerSketch(16), 1.0).isPresent());
    assertFalse(new EulerSketch(16).thresholdTest(a, 1.0).isPresent());
    assertThrows(IllegalArgumentException.class, () -> a.thresholdTest(b, Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> a.thresholdTest(new EulerSketch(64), Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> a.thresholdTest(of(24, 1.0), 1.0));
    assertThrows(NullPointerException.class, () -> a.thresholdTest(null, 1.0));
    // The threshold is placed with the coarser factor: the mixed call equals the call on
    // sketches built at the coarser factor.
    for (double threshold : new double[] {0.5, 1.0, 2.5, 45.0, 55.0, 100.0}) {
      assertEquals(
          of(4, 1.0, 2.0, 3.0, 50.0).thresholdTest(b, threshold).get(),
          a.thresholdTest(b, threshold).get());
      assertEquals(
          b.thresholdTest(of(4, 1.0, 2.0, 3.0, 50.0), threshold).get(),
          b.thresholdTest(a, threshold).get());
    }
    assertEquals(64, a.scalingFactor());
  }
}
