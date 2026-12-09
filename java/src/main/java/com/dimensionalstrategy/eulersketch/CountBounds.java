package com.dimensionalstrategy.eulersketch;

/**
 * The certain range that holds a count of values, as exact whole numbers. See
 * {@link EulerSketch#countBetweenBounds}.
 */
public final class CountBounds {
  private final long lower;
  private final long upper;

  CountBounds(long lower, long upper) {
    this.lower = lower;
    this.upper = upper;
  }

  /** The count is at least this. */
  public long lower() {
    return lower;
  }

  /** The count is at most this. */
  public long upper() {
    return upper;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof CountBounds)) {
      return false;
    }
    CountBounds other = (CountBounds) o;
    return lower == other.lower && upper == other.upper;
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(lower) + Long.hashCode(upper);
  }

  @Override
  public String toString() {
    return "CountBounds{lower=" + lower + ", upper=" + upper + "}";
  }
}
