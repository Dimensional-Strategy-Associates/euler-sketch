package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * What a one-call percentile function holds for one group: the sketch being built, and the q or
 * the array of q that its rows gave. A Trino function sees row values, never whether an argument
 * was written as a constant, so the first row's q is kept and every later row must give the
 * same one.
 */
final class Percentile implements SketchStates.Slot<LadderEulerSketch> {
  private final SketchStates.Slot<Percentile> owner;
  private LadderEulerSketch sketch;

  /** True for a NULL q or a NULL array; then {@link #quantiles} is empty. */
  boolean nullArgument;
  /** The quantiles asked for; NaN marks a NULL element, since a NaN q is never accepted. */
  double[] quantiles;

  Percentile(SketchStates.Slot<Percentile> owner) {
    this.owner = owner;
  }

  @Override
  public LadderEulerSketch get() {
    return sketch;
  }

  @Override
  public void set(LadderEulerSketch value) {
    sketch = value;
  }

  @Override
  public void addMemory(long delta) {
    owner.addMemory(delta);
  }

  boolean sameQuantiles(Percentile other) {
    return nullArgument == other.nullArgument && sameQuantiles(other.quantiles);
  }

  boolean sameQuantiles(double[] others) {
    if (quantiles.length != others.length) {
      return false;
    }
    for (int i = 0; i < others.length; i++) {
      // Bits, so that a NULL element equals a NULL element and 0.0 differs from -0.0.
      if (Double.doubleToLongBits(quantiles[i]) != Double.doubleToLongBits(others[i])) {
        return false;
      }
    }
    return true;
  }

  String describe() {
    if (nullArgument) {
      return "NULL";
    }
    return Arrays.toString(quantiles).replace("NaN", "NULL");
  }

  /** The state between stages: the quantiles, then the sketch in its own format. */
  byte[] toBytes() {
    byte[] encoded = sketch.encode();
    ByteBuffer out = ByteBuffer.allocate(5 + 8 * quantiles.length + encoded.length);
    out.put((byte) (nullArgument ? 1 : 0));
    out.putInt(quantiles.length);
    for (double q : quantiles) {
      out.putDouble(q);
    }
    out.put(encoded);
    return out.array();
  }

  static Percentile fromBytes(SketchStates.Slot<Percentile> owner, byte[] bytes) {
    ByteBuffer in = ByteBuffer.wrap(bytes);
    Percentile out = new Percentile(owner);
    out.nullArgument = in.get() != 0;
    out.quantiles = new double[in.getInt()];
    for (int i = 0; i < out.quantiles.length; i++) {
      out.quantiles[i] = in.getDouble();
    }
    byte[] encoded = new byte[in.remaining()];
    in.get(encoded);
    out.sketch = LadderEulerSketch.decode(encoded);
    return out;
  }
}
