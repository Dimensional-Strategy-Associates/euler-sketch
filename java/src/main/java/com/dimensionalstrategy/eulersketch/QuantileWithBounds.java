package com.dimensionalstrategy.eulersketch;

/**
 * A quantile with the bounds on its value and on its rank. Every bound is certain. See
 * {@link EulerSketch#quantileWithBounds}.
 */
public final class QuantileWithBounds {
  private final double value;
  private final double valueLower;
  private final double valueUpper;
  private final double rankLower;
  private final double rankUpper;

  QuantileWithBounds(double value, double valueLower, double valueUpper, double rankLower, double rankUpper) {
    this.value = value;
    this.valueLower = valueLower;
    this.valueUpper = valueUpper;
    this.rankLower = rankLower;
    this.rankUpper = rankUpper;
  }

  /** The quantile, identical to {@link EulerSketch#quantile}. */
  public double value() {
    return value;
  }

  /** Every value counted in the selected bucket is at least this. */
  public double valueLower() {
    return valueLower;
  }

  /** Every value counted in the selected bucket is at most this. */
  public double valueUpper() {
    return valueUpper;
  }

  /** The fraction of values before the selected bucket. */
  public double rankLower() {
    return rankLower;
  }

  /** The fraction of values before or in the selected bucket. */
  public double rankUpper() {
    return rankUpper;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof QuantileWithBounds)) {
      return false;
    }
    QuantileWithBounds other = (QuantileWithBounds) o;
    return Double.doubleToLongBits(value) == Double.doubleToLongBits(other.value)
        && Double.doubleToLongBits(valueLower) == Double.doubleToLongBits(other.valueLower)
        && Double.doubleToLongBits(valueUpper) == Double.doubleToLongBits(other.valueUpper)
        && Double.doubleToLongBits(rankLower) == Double.doubleToLongBits(other.rankLower)
        && Double.doubleToLongBits(rankUpper) == Double.doubleToLongBits(other.rankUpper);
  }

  @Override
  public int hashCode() {
    int h = 0;
    h = 31 * h + Double.hashCode(value);
    h = 31 * h + Double.hashCode(valueLower);
    h = 31 * h + Double.hashCode(valueUpper);
    h = 31 * h + Double.hashCode(rankLower);
    h = 31 * h + Double.hashCode(rankUpper);
    return h;
  }

  @Override
  public String toString() {
    return "QuantileWithBounds{" + "value=" + value
        + ", valueLower=" + valueLower
        + ", valueUpper=" + valueUpper
        + ", rankLower=" + rankLower
        + ", rankUpper=" + rankUpper + "}";
  }
}
