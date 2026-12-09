package com.dimensionalstrategy.eulersketch;

/**
 * The certain range that holds the rank of a value: the fraction of a sketch's values at or
 * below it. Both bounds are from 0 to 1. See {@link EulerSketch#rankBounds}.
 */
public final class RankBounds {
  private final double lower;
  private final double upper;

  RankBounds(double lower, double upper) {
    this.lower = lower;
    this.upper = upper;
  }

  /** The rank is at least this. */
  public double lower() {
    return lower;
  }

  /** The rank is at most this. */
  public double upper() {
    return upper;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof RankBounds)) {
      return false;
    }
    RankBounds other = (RankBounds) o;
    return Double.doubleToLongBits(lower) == Double.doubleToLongBits(other.lower)
        && Double.doubleToLongBits(upper) == Double.doubleToLongBits(other.upper);
  }

  @Override
  public int hashCode() {
    return 31 * Double.hashCode(lower) + Double.hashCode(upper);
  }

  @Override
  public String toString() {
    return "RankBounds{lower=" + lower + ", upper=" + upper + "}";
  }
}
