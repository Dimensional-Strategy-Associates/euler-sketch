package com.dimensionalstrategy.eulersketch;

import java.util.OptionalDouble;

/**
 * The result of a threshold test of sketch A against sketch B. See
 * {@link EulerSketch#thresholdTest}.
 */
public final class ThresholdTestResult {
  private final double shareA;
  private final double shareB;
  private final OptionalDouble pValue;

  ThresholdTestResult(double shareA, double shareB, OptionalDouble pValue) {
    this.shareA = shareA;
    this.shareB = shareB;
    this.pValue = pValue;
  }

  /** The share of A's values above the split. */
  public double shareA() {
    return shareA;
  }

  /** The share of B's values above the split. */
  public double shareB() {
    return shareB;
  }

  /** The two-sided p-value, or empty when every value of both sketches is on one side of the split. */
  public OptionalDouble pValue() {
    return pValue;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof ThresholdTestResult)) {
      return false;
    }
    ThresholdTestResult other = (ThresholdTestResult) o;
    return Double.doubleToLongBits(shareA) == Double.doubleToLongBits(other.shareA)
        && Double.doubleToLongBits(shareB) == Double.doubleToLongBits(other.shareB)
        && bits(pValue) == bits(other.pValue);
  }

  @Override
  public int hashCode() {
    int h = 0;
    h = 31 * h + Double.hashCode(shareA);
    h = 31 * h + Double.hashCode(shareB);
    h = 31 * h + pValue.hashCode();
    return h;
  }

  @Override
  public String toString() {
    return "ThresholdTestResult{" + "shareA=" + shareA
        + ", shareB=" + shareB
        + ", pValue=" + (pValue.isPresent() ? String.valueOf(pValue.getAsDouble()) : "null") + "}";
  }

  private static long bits(OptionalDouble d) {
    // No double has these bits after doubleToLongBits, which folds every NaN into one.
    return d.isPresent() ? Double.doubleToLongBits(d.getAsDouble()) : 0x7ff0000000000001L;
  }
}
