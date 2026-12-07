package com.dimensionalstrategy.eulersketch.spark

import org.apache.spark.sql.Column
import org.apache.spark.sql.functions.{call_function, lit}

/**
 * The ten functions for the DataFrame API, with the same names and arguments as in SQL:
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
}
