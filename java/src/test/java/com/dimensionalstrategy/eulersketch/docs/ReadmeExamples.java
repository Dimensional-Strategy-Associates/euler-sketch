package com.dimensionalstrategy.eulersketch.docs;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import java.math.BigDecimal;

// The Java examples of README.md and java/README.md. Each page shows the lines between a pair
// of markers, and docs/check_examples.py fails if the two copies differ. ReadmeExamplesTest
// runs them.
public class ReadmeExamples {
  /** The example of the root README. */
  public static LadderEulerSketch rootReadme(double[] latencies) {
    // docs:begin root-readme
    LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5);
    for (double latency : latencies) {
      sketch.add(latency);
    }
    double median = sketch.quantile(0.5).getAsDouble();

    byte[] bytes = sketch.encode();          // the shared byte format
    String text = sketch.toText();           // the same sketch as one line of Base64
    LadderEulerSketch other = LadderEulerSketch.decode(bytes);
    sketch.merge(other);
    // docs:end root-readme
    check(median > 0 && text.length() > bytes.length);
    return sketch;
  }

  /** The example of java/README.md. */
  public static LadderEulerSketch javaReadme() {
    // docs:begin java-readme
    LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5); // about 1%
    sketch.add(12.5);
    sketch.addLong(42L);
    sketch.addDecimal(new BigDecimal("19.99"));
    double median = sketch.quantile(0.5).getAsDouble();
    byte[] bytes = sketch.encode();
    String text = sketch.toText();
    // docs:end java-readme
    check(Math.abs(median - 19.99) <= 0.01 * 19.99);
    check(LadderEulerSketch.fromText(text).count() == 3 && bytes.length > 0);
    return sketch;
  }

  private static void check(boolean condition) {
    if (!condition) {
      throw new AssertionError("a README example gave an unexpected result");
    }
  }
}
