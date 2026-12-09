package com.dimensionalstrategy.eulersketch.spark

import org.apache.spark.sql.Column
import org.apache.spark.sql.functions.{call_function, lit}

/**
 * The twenty-two functions for the DataFrame API, with the same names and arguments as in SQL:
 *
 * {{{
 * import com.dimensionalstrategy.eulersketch.spark.functions._
 * df.groupBy("day").agg(euler_sketch_agg(col("latency_ms")).as("sketch"))
 * }}}
 *
 * They call the SQL functions by name, so the session needs them: set `spark.sql.extensions` to
 * [[EulerSketchExtensions]] or call [[EulerSketchFunctions.register]].
 */
object functions {

  /** Builds a sketch at the default accuracy level, 5 (about 1%). */
  def euler_sketch_agg(value: Column): Column = call_function("euler_sketch_agg", value)

  /**
   * Builds a sketch at an accuracy level, a whole number from 1 (about 16%) to 16 (about
   * 0.0005%). The level is not a scaling factor.
   */
  def euler_sketch_agg(value: Column, accuracyLevel: Int): Column =
    call_function("euler_sketch_agg", value, lit(accuracyLevel))

  /** Merges a column of sketches. */
  def euler_sketch_merge_agg(sketch: Column): Column =
    call_function("euler_sketch_merge_agg", sketch)

  /** Merges two sketches. */
  def euler_sketch_merge(a: Column, b: Column): Column = call_function("euler_sketch_merge", a, b)

  /** The value at quantile q, from 0 to 1. */
  def euler_sketch_quantile(sketch: Column, q: Column): Column =
    call_function("euler_sketch_quantile", sketch, q)

  /** The value at quantile q, from 0 to 1. */
  def euler_sketch_quantile(sketch: Column, q: Double): Column =
    euler_sketch_quantile(sketch, lit(q))

  /** The values at an array of quantiles. */
  def euler_sketch_quantiles(sketch: Column, quantiles: Column): Column =
    call_function("euler_sketch_quantiles", sketch, quantiles)

  /** The total number of values counted. */
  def euler_sketch_count(sketch: Column): Column = call_function("euler_sketch_count", sketch)

  /** The relative accuracy α. */
  def euler_sketch_accuracy(sketch: Column): Column =
    call_function("euler_sketch_accuracy", sketch)

  /** The accuracy level, 1 to 16, or NULL for a sketch that has none. */
  def euler_sketch_accuracy_level(sketch: Column): Column =
    call_function("euler_sketch_accuracy_level", sketch)

  /** The text form: Base64 on one line. */
  def euler_sketch_to_text(sketch: Column): Column = call_function("euler_sketch_to_text", sketch)

  /** Reads a sketch from its text form. */
  def euler_sketch_from_text(text: Column): Column = call_function("euler_sketch_from_text", text)

  /**
   * The value at quantile q of a numeric column, at the default accuracy level: what
   * `euler_sketch_quantile` returns for the sketch `euler_sketch_agg` builds. q is a fraction
   * from 0 to 1, not a percentage.
   */
  def euler_approx_percentile(value: Column, q: Double): Column =
    call_function("euler_approx_percentile", value, lit(q))

  /** The value at quantile q of a numeric column, at an accuracy level from 1 to 16. */
  def euler_approx_percentile(value: Column, q: Double, accuracyLevel: Int): Column =
    call_function("euler_approx_percentile", value, lit(q), lit(accuracyLevel))

  /** The values at several quantiles of a numeric column, from one sketch. */
  def euler_approx_percentiles(value: Column, quantiles: Array[Double]): Column =
    call_function("euler_approx_percentiles", value, lit(quantiles))

  /** The values at several quantiles of a numeric column, at an accuracy level from 1 to 16. */
  def euler_approx_percentiles(value: Column, quantiles: Array[Double], accuracyLevel: Int): Column =
    call_function("euler_approx_percentiles", value, lit(quantiles), lit(accuracyLevel))

  /** The certain range that holds the fraction of values at or below `value`. */
  def euler_sketch_rank_bounds(sketch: Column, value: Column): Column =
    call_function("euler_sketch_rank_bounds", sketch, value)

  /** The certain range that holds the fraction of values at or below `value`. */
  def euler_sketch_rank_bounds(sketch: Column, value: Double): Column =
    euler_sketch_rank_bounds(sketch, lit(value))

  /**
   * The certain range that holds the number of values above `low` and at or below `high`. A
   * NULL threshold means no limit on that side.
   */
  def euler_sketch_count_between_bounds(sketch: Column, low: Column, high: Column): Column =
    call_function("euler_sketch_count_between_bounds", sketch, low, high)

  /** The value at quantile q with the bounds on its value and on its rank. */
  def euler_sketch_quantile_with_bounds(sketch: Column, q: Column): Column =
    call_function("euler_sketch_quantile_with_bounds", sketch, q)

  /** The value at quantile q with the bounds on its value and on its rank. */
  def euler_sketch_quantile_with_bounds(sketch: Column, q: Double): Column =
    euler_sketch_quantile_with_bounds(sketch, lit(q))

  /** The estimated sum of the values: within the sketch's accuracy, not exact. */
  def euler_sketch_sum(sketch: Column): Column = call_function("euler_sketch_sum", sketch)

  /** The estimated mean of the values: within the sketch's accuracy, not exact. */
  def euler_sketch_mean(sketch: Column): Column = call_function("euler_sketch_mean", sketch)

  /** The estimated sum with bounds that always contain the true sum. */
  def euler_sketch_sum_with_bounds(sketch: Column): Column =
    call_function("euler_sketch_sum_with_bounds", sketch)

  /** The estimated mean with bounds that always contain the true mean. */
  def euler_sketch_mean_with_bounds(sketch: Column): Column =
    call_function("euler_sketch_mean_with_bounds", sketch)

  /** Removes sketch b's counts from sketch a. */
  def euler_sketch_subtract(a: Column, b: Column): Column =
    call_function("euler_sketch_subtract", a, b)

  /** Tests whether values of sketch a tend to be larger than values of sketch b. */
  def euler_sketch_ab_mann_whitney(a: Column, b: Column): Column =
    call_function("euler_sketch_ab_mann_whitney", a, b)

  /** Tests whether the share of values above `threshold` differs between the two sketches. */
  def euler_sketch_ab_threshold_test(a: Column, b: Column, threshold: Column): Column =
    call_function("euler_sketch_ab_threshold_test", a, b, threshold)

  /** Tests whether the share of values above `threshold` differs between the two sketches. */
  def euler_sketch_ab_threshold_test(a: Column, b: Column, threshold: Double): Column =
    euler_sketch_ab_threshold_test(a, b, lit(threshold))
}
