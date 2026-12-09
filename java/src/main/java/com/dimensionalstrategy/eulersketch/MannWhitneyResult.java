package com.dimensionalstrategy.eulersketch;

import java.util.OptionalDouble;

/**
 * The result of a Mann-Whitney test of sketch A against sketch B. See
 * {@link EulerSketch#mannWhitney}.
 */
public final class MannWhitneyResult {
  private final double probability;
  private final double probabilityLower;
  private final double probabilityUpper;
  private final OptionalDouble pValue;

  MannWhitneyResult(double probability, double probabilityLower, double probabilityUpper, OptionalDouble pValue) {
    this.probability = probability;
    this.probabilityLower = probabilityLower;
    this.probabilityUpper = probabilityUpper;
    this.pValue = pValue;
  }

  /** The share of pairs, one value from each sketch, in which A's value is the larger, with a tie counted as half. */
  public double probability() {
    return probability;
  }

  /** The share if every tied pair went B's way. */
  public double probabilityLower() {
    return probabilityLower;
  }

  /** The share if every tied pair went A's way. */
  public double probabilityUpper() {
    return probabilityUpper;
  }

  /** The two-sided p-value, or empty when every value of both sketches is in one bucket. */
  public OptionalDouble pValue() {
    return pValue;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof MannWhitneyResult)) {
      return false;
    }
    MannWhitneyResult other = (MannWhitneyResult) o;
    return Double.doubleToLongBits(probability) == Double.doubleToLongBits(other.probability)
        && Double.doubleToLongBits(probabilityLower) == Double.doubleToLongBits(other.probabilityLower)
        && Double.doubleToLongBits(probabilityUpper) == Double.doubleToLongBits(other.probabilityUpper)
        && bits(pValue) == bits(other.pValue);
  }

  @Override
  public int hashCode() {
    int h = 0;
    h = 31 * h + Double.hashCode(probability);
    h = 31 * h + Double.hashCode(probabilityLower);
    h = 31 * h + Double.hashCode(probabilityUpper);
    h = 31 * h + pValue.hashCode();
    return h;
  }

  @Override
  public String toString() {
    return "MannWhitneyResult{" + "probability=" + probability
        + ", probabilityLower=" + probabilityLower
        + ", probabilityUpper=" + probabilityUpper
        + ", pValue=" + (pValue.isPresent() ? String.valueOf(pValue.getAsDouble()) : "null") + "}";
  }

  private static long bits(OptionalDouble d) {
    // No double has these bits after doubleToLongBits, which folds every NaN into one.
    return d.isPresent() ? Double.doubleToLongBits(d.getAsDouble()) : 0x7ff0000000000001L;
  }
}
