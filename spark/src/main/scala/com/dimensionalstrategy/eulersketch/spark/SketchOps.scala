package com.dimensionalstrategy.eulersketch.spark

import com.dimensionalstrategy.eulersketch.{EulerSketch, MalformedSketchException}

/**
 * The error every `euler_sketch_` function raises at run time: malformed sketch bytes or text, a
 * quantile outside 0 to 1, or sketches that cannot merge. Spark reports it as the cause of the
 * failed query.
 *
 * @param function the SQL function that failed, such as `euler_sketch_quantile`
 * @param code a short stable name for the reason: `malformed_sketch`, `invalid_quantile`,
 *     `incompatible_factors`, `count_limit` or `total_overflow`
 */
final class EulerSketchFunctionException(
    val function: String,
    val code: String,
    detail: String,
    cause: Throwable)
  extends RuntimeException(s"$function: $detail ($code)", cause)

/**
 * The few steps the functions share. Everything about the format, the merge rule and the
 * quantile walk stays in the Java core; this only turns its exceptions into the plugin's own.
 */
private[spark] object SketchOps {

  def decode(function: String, bytes: Array[Byte]): EulerSketch =
    try EulerSketch.decode(bytes)
    catch {
      case e: MalformedSketchException => throw malformed(function, e)
    }

  def fromText(function: String, text: String): EulerSketch =
    try EulerSketch.fromText(text)
    catch {
      case e: MalformedSketchException => throw malformed(function, e)
    }

  private def malformed(function: String, e: MalformedSketchException) =
    new EulerSketchFunctionException(function, "malformed_sketch", e.getMessage, e)

  /** Merges `other` into `into`, which keeps the coarser scaling factor. */
  def merge(function: String, into: EulerSketch, other: EulerSketch): Unit =
    try into.merge(other)
    catch {
      case e: ArithmeticException =>
        val code = if (e.getMessage.contains("total")) "total_overflow" else "count_limit"
        throw new EulerSketchFunctionException(function, code, e.getMessage, e)
      case e: IllegalArgumentException =>
        throw new EulerSketchFunctionException(function, "incompatible_factors", e.getMessage, e)
    }

  /** A quantile must be from 0 to 1; NaN is not. Checked before the sketch is looked at. */
  def checkQuantile(function: String, q: Double): Unit =
    if (!(q >= 0.0 && q <= 1.0)) {
      throw new EulerSketchFunctionException(
        function, "invalid_quantile", s"quantile must be from 0 to 1, got $q", null)
    }

  /** The value at quantile q, or null for an empty sketch. */
  def quantile(sketch: EulerSketch, q: Double): Any = {
    val v = sketch.quantile(q)
    if (v.isPresent) v.getAsDouble else null
  }
}
