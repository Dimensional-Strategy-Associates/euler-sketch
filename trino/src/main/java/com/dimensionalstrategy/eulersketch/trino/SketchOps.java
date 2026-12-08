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
 * {@code count_limit} or {@code total_overflow}.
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
}
