package com.dimensionalstrategy.eulersketch;

/**
 * An estimate with a lower and an upper bound that always contain the true number. See
 * {@link EulerSketch#sumWithBounds} and {@link EulerSketch#meanWithBounds}.
 */
public final class ValueWithBounds {
  private final double value;
  private final double lower;
  private final double upper;

  ValueWithBounds(double value, double lower, double upper) {
    this.value = value;
    this.lower = lower;
    this.upper = upper;
  }

  /** The estimate. */
  public double value() {
    return value;
  }

  /** The true number is at least this. */
  public double lower() {
    return lower;
  }

  /** The true number is at most this. */
  public double upper() {
    return upper;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof ValueWithBounds)) {
      return false;
    }
    ValueWithBounds other = (ValueWithBounds) o;
    return Double.doubleToLongBits(value) == Double.doubleToLongBits(other.value)
        && Double.doubleToLongBits(lower) == Double.doubleToLongBits(other.lower)
        && Double.doubleToLongBits(upper) == Double.doubleToLongBits(other.upper);
  }

  @Override
  public int hashCode() {
    int h = 0;
    h = 31 * h + Double.hashCode(value);
    h = 31 * h + Double.hashCode(lower);
    h = 31 * h + Double.hashCode(upper);
    return h;
  }

  @Override
  public String toString() {
    return "ValueWithBounds{" + "value=" + value
        + ", lower=" + lower
        + ", upper=" + upper + "}";
  }
}
