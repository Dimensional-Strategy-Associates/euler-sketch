package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The worked example of docs/SPEC.md: ten values at m = 16 encode to 14 bytes. */
class WorkedExampleTest {
  static final String CANONICAL = "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00";
  static final double[] VALUES = {1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0, -1.5};

  static EulerSketch build() {
    EulerSketch sketch = new EulerSketch(16);
    for (double v : VALUES) {
      sketch.add(v);
    }
    return sketch;
  }

  @Test
  void bucketsMatchTheSpec() {
    EulerSketch sketch = build();
    assertEquals(10, sketch.count());
    assertEquals(1, sketch.zeroCount);
    assertEquals(4, sketch.positive.get(0));
    assertEquals(2, sketch.positive.get(1));
    assertEquals(1, sketch.positive.get(2));
    assertEquals(1, sketch.positive.get(34));
    assertEquals(4, sketch.positive.size());
    assertEquals(1, sketch.negative.get(20));
    assertEquals(1, sketch.negative.size());
  }

  @Test
  void encodesToTheFourteenBytes() {
    assertEquals(CANONICAL, Hex.hex(build().encode()));
  }

  @Test
  void decodesAndReencodesIdentically() {
    EulerSketch decoded = EulerSketch.decode(Hex.bytes(CANONICAL));
    assertEquals(16, decoded.scalingFactor());
    assertEquals(10, decoded.count());
    assertEquals(CANONICAL, Hex.hex(decoded.encode()));
  }

  @Test
  void denseAlternativeDecodesToTheSameSketch() {
    // Flags 0x34: both stores dense, zero count present. The store bytes are the spec's own.
    String dense = "01 34 10 01" + " 23 00 03 54 00 00 00 00 00 00 01 04" + " 01 28 01 01";
    assertEquals(CANONICAL, Hex.hex(EulerSketch.decode(Hex.bytes(dense)).encode()));
  }

  @Test
  void medianStopsAtPositiveBucketZero() {
    EulerSketch sketch = build();
    double gamma = StrictMath.exp(1.0 / 50.0);
    double c = (2.0 * gamma) / (gamma + 1.0);
    double median = sketch.quantile(0.5).getAsDouble();
    assertEquals(c, median); // v̂(0) = exp(0) × c, bit for bit
    assertEquals(1.01, median, 1e-4);
    assertEquals(1.9936, sketch.value(34), 5e-5);
    assertEquals(-sketch.value(20), sketch.quantile(0.0).getAsDouble());
    assertEquals(sketch.value(34), sketch.quantile(1.0).getAsDouble());
  }

  @Test
  void accuracyIsAboutOnePercent() {
    assertEquals(Math.tanh(0.01), build().relativeAccuracy(), 1e-15);
  }
}
