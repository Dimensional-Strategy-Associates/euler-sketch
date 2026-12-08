package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * What {@code euler_sketch_merge_agg} has seen so far in one group, once at least one sketch
 * went in: the merged sketch and every distinct scaling factor among the inputs.
 *
 * <p>The factors are kept so that the result never depends on row order. Merging 4 with 2 and
 * then 6 would succeed, since 2 divides both, while 4 with 6 first would fail; remembering 4
 * makes both orders fail alike. Factors that all divide one another form a chain of at most 16,
 * so the list stays tiny, and ladder sketches, the only kind the connectors build, always pass.
 */
final class Merged {
  private EulerSketch sketch;
  private int[] factors = new int[0];

  EulerSketch sketch() {
    return sketch;
  }

  long sizeInMemory() {
    return 64 + 4L * factors.length + SketchStates.sizeOf(sketch);
  }

  /** Takes ownership of {@code other}, which the caller must not use again. */
  void add(EulerSketch other) {
    note(other.scalingFactor());
    if (sketch == null) {
      sketch = other;
    } else {
      SketchOps.merge(EulerSketchMergeAggFunction.NAME, sketch, other);
    }
  }

  void addAll(Merged other) {
    for (int factor : other.factors) {
      note(factor);
    }
    SketchOps.merge(EulerSketchMergeAggFunction.NAME, sketch, other.sketch);
  }

  private void note(int m) {
    for (int f : factors) {
      if (f == m) {
        return;
      }
    }
    for (int f : factors) {
      if (f % m != 0 && m % f != 0) {
        throw SketchOps.error(
            EulerSketchMergeAggFunction.NAME,
            "incompatible_factors",
            "cannot merge scaling factors " + f + " and " + m + ": neither divides the other",
            null);
      }
    }
    factors = Arrays.copyOf(factors, factors.length + 1);
    factors[factors.length - 1] = m;
  }

  /**
   * The state between stages: the factor list, then the sketch in its own format. These bytes
   * never leave the query.
   */
  byte[] toBytes() {
    byte[] encoded = sketch.encode();
    ByteBuffer out = ByteBuffer.allocate(4 + 4 * factors.length + encoded.length);
    out.putInt(factors.length);
    for (int f : factors) {
      out.putInt(f);
    }
    out.put(encoded);
    return out.array();
  }

  static Merged fromBytes(byte[] bytes) {
    ByteBuffer in = ByteBuffer.wrap(bytes);
    Merged merged = new Merged();
    merged.factors = new int[in.getInt()];
    for (int i = 0; i < merged.factors.length; i++) {
      merged.factors[i] = in.getInt();
    }
    byte[] encoded = new byte[in.remaining()];
    in.get(encoded);
    merged.sketch = EulerSketch.decode(encoded);
    return merged;
  }
}
