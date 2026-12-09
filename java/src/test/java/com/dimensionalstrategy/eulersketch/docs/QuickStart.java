package com.dimensionalstrategy.eulersketch.docs;

// The Java example of docs/usage/quick-start.md. The page shows the lines between the two
// markers, and docs/check_examples.py fails if the two copies differ. QuickStartTest runs it.
// docs:begin quick-start
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import com.dimensionalstrategy.eulersketch.RankBounds;
import java.math.BigDecimal;

public class QuickStart {
  public static void main(String[] args) {
    LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5); // level 5 is about 1%
    for (int i = 1; i <= 1000; i++) {
      sketch.add(i * 0.5);                        // a double
    }
    sketch.addLong(42L);                          // a whole number, converted exactly
    sketch.addDecimal(new BigDecimal("19.99"));   // a decimal, converted exactly

    double median = sketch.quantile(0.5).getAsDouble();  // empty for an empty sketch
    RankBounds rank = sketch.rankBounds(100.0).get();    // certain bounds on the share at or below 100
    System.out.println(sketch.count() + " values, median " + median);
    System.out.println("share at or below 100: " + rank.lower() + " to " + rank.upper());

    byte[] bytes = sketch.encode();               // the shared byte format
    String text = sketch.toText();                // the same bytes as one line of Base64
    LadderEulerSketch other = LadderEulerSketch.decode(bytes);
    sketch.merge(other);                          // in place
    System.out.println(sketch.count() + " values after the merge, " + bytes.length + " bytes, "
        + text.length() + " characters of text");
  }
}
// docs:end quick-start
