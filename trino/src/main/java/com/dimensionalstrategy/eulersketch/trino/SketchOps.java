package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.MalformedSketchException;
import io.airlift.slice.Slice;
import io.trino.spi.StandardErrorCode;
import io.trino.spi.TrinoException;

/**
 * The few steps the functions share. Everything about the format, the merge rule and the
 * quantile walk stays in the Java core; this only turns its exceptions into Trino's.
 *
 * <p>Every failure is a {@link TrinoException} with Trino's {@code INVALID_FUNCTION_ARGUMENT}
 * code, so Trino reports it as a user error. Its message names the function and ends with a
 * short stable name for the reason, in brackets: {@code malformed_sketch},
 * {@code invalid_quantile}, {@code invalid_accuracy_level}, {@code incompatible_factors},
 * {@code count_limit}, {@code total_overflow}, {@code invalid_value}, {@code invalid_range},
 * {@code sum_too_large} or {@code negative_count}.
 */
final class SketchOps {
  private SketchOps() {}

  static TrinoException error(String function, String code, String detail, Throwable cause) {
    return new TrinoException(
        StandardErrorCode.INVALID_FUNCTION_ARGUMENT,
        function + ": " + detail + " (" + code + ")",
        cause);
  }

  static EulerSketch decode(String function, Slice bytes) {
    try {
      return EulerSketch.decode(bytes.getBytes());
    } catch (MalformedSketchException e) {
      throw error(function, "malformed_sketch", e.getMessage(), e);
    }
  }

  static EulerSketch fromText(String function, Slice text) {
    try {
      return EulerSketch.fromText(text.toStringUtf8());
    } catch (MalformedSketchException e) {
      throw error(function, "malformed_sketch", e.getMessage(), e);
    }
  }

  /** Merges {@code other} into {@code into}, which keeps the coarser scaling factor. */
  static void merge(String function, EulerSketch into, EulerSketch other) {
    try {
      into.merge(other);
    } catch (ArithmeticException e) {
      String code = e.getMessage().contains("total") ? "total_overflow" : "count_limit";
      throw error(function, code, e.getMessage(), e);
    } catch (IllegalArgumentException e) {
      throw error(function, "incompatible_factors", e.getMessage(), e);
    }
  }

  /** A quantile must be from 0 to 1; NaN is not. Checked before the sketch is looked at. */
  static void checkQuantile(String function, double q) {
    if (!(q >= 0.0 && q <= 1.0)) {
      throw error(function, "invalid_quantile", "quantile must be from 0 to 1, got " + q, null);
    }
  }

  /** A value or a threshold must not be NaN. Checked before the sketch is looked at. */
  static void checkNotNaN(String function, String name, double v) {
    if (Double.isNaN(v)) {
      throw error(function, "invalid_value", name + " must not be NaN", null);
    }
  }

  /** The error for a sum, or one of its bounds, that is too large for a double. */
  static TrinoException sumTooLarge(String function, ArithmeticException e) {
    return error(function, "sum_too_large", e.getMessage(), e);
  }

  /** Removes {@code other}'s counts from {@code from}, which keeps the coarser scaling factor. */
  static void subtract(String function, EulerSketch from, EulerSketch other) {
    try {
      from.subtract(other);
    } catch (ArithmeticException e) {
      String code = e.getMessage().contains("below zero") ? "negative_count" : "count_limit";
      throw error(function, code, e.getMessage(), e);
    } catch (IllegalArgumentException e) {
      throw error(function, "incompatible_factors", e.getMessage(), e);
    }
  }

  /** The two sketches of a test must have factors that divide one another. */
  static void checkFactors(String function, EulerSketch a, EulerSketch b) {
    int m = a.scalingFactor();
    int n = b.scalingFactor();
    if (m % n != 0 && n % m != 0) {
      throw error(
          function,
          "incompatible_factors",
          "cannot compare scaling factors " + m + " and " + n + ": neither divides the other",
          null);
    }
  }

  /** The error for a test whose fold of the finer sketch would take a count to 2^56. */
  static TrinoException countLimit(String function, ArithmeticException e) {
    return error(function, "count_limit", e.getMessage(), e);
  }
}
