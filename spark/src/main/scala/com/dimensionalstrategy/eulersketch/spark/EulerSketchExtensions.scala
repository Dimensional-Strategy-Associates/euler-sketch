package com.dimensionalstrategy.eulersketch.spark

import com.dimensionalstrategy.eulersketch.LadderEulerSketch
import org.apache.spark.sql.{SparkSession, SparkSessionExtensions}
import org.apache.spark.sql.catalyst.FunctionIdentifier
import org.apache.spark.sql.catalyst.analysis.FunctionRegistry
import org.apache.spark.sql.catalyst.expressions.{Expression, ExpressionInfo, Literal}

/**
 * Adds the twenty-two functions to every session:
 *
 * {{{
 * spark.sql.extensions=com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions
 * }}}
 */
class EulerSketchExtensions extends (SparkSessionExtensions => Unit) {
  override def apply(extensions: SparkSessionExtensions): Unit =
    EulerSketchFunctions.all.foreach(extensions.injectFunction)
}

/** The twenty-two SQL functions, and a way to add them to a session that is already running. */
object EulerSketchFunctions {
  private type Builder = Seq[Expression] => Expression
  private type Description = (FunctionIdentifier, ExpressionInfo, Builder)

  private val AccuracyLevelNote =
    " accuracy_level is a whole number from 1 to 16 and defaults to 5 (about 1%); each level is" +
      " twice as accurate as the one before. It is not a scaling factor: level 16 is about 0.0005%."

  private val QuantileNote =
    " q is a fraction from 0 to 1, not a percentage, and must be a constant."

  private def defaultLevel: Expression = Literal(LadderEulerSketch.DEFAULT_ACCURACY_LEVEL)

  /** One entry per function, in the order of the tables in docs/SPEC.md. */
  private[spark] val all: Seq[Description] = Seq(
    describe[EulerSketchAgg](
      EulerSketchAgg.Name, "value[, accuracy_level]", "agg_funcs",
      "Builds a sketch from a numeric column, or NULL when there is no value to count." +
        AccuracyLevelNote,
      "1 or 2 arguments") {
      case Seq(value) => new EulerSketchAgg(value)
      case Seq(value, level) => EulerSketchAgg(value, level)
    },
    describe[EulerSketchMergeAgg](
      EulerSketchMergeAgg.Name, "sketch", "agg_funcs",
      "Merges sketches, skipping NULLs. Returns NULL over no sketches.",
      "1 argument") { case Seq(sketch) => new EulerSketchMergeAgg(sketch) },
    describe[EulerSketchMerge](
      "euler_sketch_merge", "a, b", "misc_funcs",
      "Merges two sketches, at the coarser of their accuracy levels.",
      "2 arguments") { case Seq(a, b) => EulerSketchMerge(a, b) },
    describe[EulerSketchQuantile](
      "euler_sketch_quantile", "sketch, q", "misc_funcs",
      "Returns the value at quantile q, from 0 to 1, such as 0.5 for the median.",
      "2 arguments") { case Seq(sketch, q) => EulerSketchQuantile(sketch, q) },
    describe[EulerSketchQuantiles](
      "euler_sketch_quantiles", "sketch, array", "misc_funcs",
      "Returns the values at several quantiles, in the order asked.",
      "2 arguments") { case Seq(sketch, qs) => EulerSketchQuantiles(sketch, qs) },
    describe[EulerSketchCount](
      "euler_sketch_count", "sketch", "misc_funcs",
      "Returns the total number of values counted.",
      "1 argument") { case Seq(sketch) => EulerSketchCount(sketch) },
    describe[EulerSketchAccuracy](
      "euler_sketch_accuracy", "sketch", "misc_funcs",
      "Returns the sketch's relative accuracy, such as 0.0099997 at accuracy level 5.",
      "1 argument") { case Seq(sketch) => EulerSketchAccuracy(sketch) },
    describe[EulerSketchAccuracyLevel](
      "euler_sketch_accuracy_level", "sketch", "misc_funcs",
      "Returns the sketch's accuracy level, 1 to 16, or NULL when it has none." +
        " The level is not the scaling factor.",
      "1 argument") { case Seq(sketch) => EulerSketchAccuracyLevel(sketch) },
    describe[EulerSketchToText](
      "euler_sketch_to_text", "sketch", "misc_funcs",
      "Returns the sketch's text form: Base64 on one line.",
      "1 argument") { case Seq(sketch) => EulerSketchToText(sketch) },
    describe[EulerSketchFromText](
      "euler_sketch_from_text", "text", "misc_funcs",
      "Reads a sketch from its text form.",
      "1 argument") { case Seq(text) => EulerSketchFromText(text) },
    describe[EulerApproxPercentile](
      EulerApproxPercentile.Name, "value, q[, accuracy_level]", "agg_funcs",
      "Returns the value at quantile q of a numeric column, or NULL when there is no value to" +
        " count: what euler_sketch_quantile returns for the sketch euler_sketch_agg builds." +
        QuantileNote + AccuracyLevelNote,
      "2 or 3 arguments") {
      case Seq(value, q) => EulerApproxPercentile(value, q, defaultLevel, several = false)
      case Seq(value, q, level) => EulerApproxPercentile(value, q, level, several = false)
    },
    describe[EulerApproxPercentile](
      EulerApproxPercentile.SeveralName, "value, array[, accuracy_level]", "agg_funcs",
      "Returns the values at several quantiles of a numeric column, from one sketch, in the" +
        " order asked." + QuantileNote + AccuracyLevelNote,
      "2 or 3 arguments") {
      case Seq(value, qs) => EulerApproxPercentile(value, qs, defaultLevel, several = true)
      case Seq(value, qs, level) => EulerApproxPercentile(value, qs, level, several = true)
    },
    describe[EulerSketchRankBounds](
      "euler_sketch_rank_bounds", "sketch, value", "misc_funcs",
      "Returns the certain range (lower, upper) that holds the fraction of values at or below" +
        " value.",
      "2 arguments") { case Seq(sketch, value) => EulerSketchRankBounds(sketch, value) },
    describe[EulerSketchCountBetweenBounds](
      "euler_sketch_count_between_bounds", "sketch, low, high", "misc_funcs",
      "Returns the certain range (lower, upper) that holds the number of values above low and" +
        " at or below high. A NULL threshold means no limit on that side.",
      "3 arguments") {
      case Seq(sketch, low, high) => EulerSketchCountBetweenBounds(sketch, low, high)
    },
    describe[EulerSketchQuantileWithBounds](
      "euler_sketch_quantile_with_bounds", "sketch, q", "misc_funcs",
      "Returns the value at quantile q with the bounds on its value and on its rank: value," +
        " value_lower, value_upper, rank_lower, rank_upper.",
      "2 arguments") { case Seq(sketch, q) => EulerSketchQuantileWithBounds(sketch, q) },
    describe[EulerSketchSum](
      "euler_sketch_sum", "sketch", "misc_funcs",
      "Returns the estimated sum of the values: within the sketch's accuracy, not exact.",
      "1 argument") { case Seq(sketch) => EulerSketchSum(sketch) },
    describe[EulerSketchMean](
      "euler_sketch_mean", "sketch", "misc_funcs",
      "Returns the estimated mean of the values: within the sketch's accuracy, not exact.",
      "1 argument") { case Seq(sketch) => EulerSketchMean(sketch) },
    describe[EulerSketchSumWithBounds](
      "euler_sketch_sum_with_bounds", "sketch", "misc_funcs",
      "Returns the estimated sum with bounds that always contain the true sum: value, lower," +
        " upper.",
      "1 argument") { case Seq(sketch) => EulerSketchSumWithBounds(sketch) },
    describe[EulerSketchMeanWithBounds](
      "euler_sketch_mean_with_bounds", "sketch", "misc_funcs",
      "Returns the estimated mean with bounds that always contain the true mean: value, lower," +
        " upper.",
      "1 argument") { case Seq(sketch) => EulerSketchMeanWithBounds(sketch) },
    describe[EulerSketchSubtract](
      "euler_sketch_subtract", "a, b", "misc_funcs",
      "Removes sketch b's counts from sketch a, the inverse of euler_sketch_merge.",
      "2 arguments") { case Seq(a, b) => EulerSketchSubtract(a, b) },
    describe[EulerSketchAbMannWhitney](
      "euler_sketch_ab_mann_whitney", "a, b", "misc_funcs",
      "Tests whether values of sketch a tend to be larger than values of sketch b:" +
        " probability, probability_lower, probability_upper, p_value.",
      "2 arguments") { case Seq(a, b) => EulerSketchAbMannWhitney(a, b) },
    describe[EulerSketchAbThresholdTest](
      "euler_sketch_ab_threshold_test", "a, b, threshold", "misc_funcs",
      "Tests whether the share of values above threshold differs between the two sketches:" +
        " share_a, share_b, p_value.",
      "3 arguments") {
      case Seq(a, b, threshold) => EulerSketchAbThresholdTest(a, b, threshold)
    }
  )

  /** The functions' names, in the same order. */
  val names: Seq[String] = all.map(_._1.funcName)

  private def describe[T](
      name: String, arguments: String, group: String, usage: String, expected: String)(
      build: PartialFunction[Seq[Expression], Expression])(
      implicit tag: scala.reflect.ClassTag[T]): Description = {
    val info = new ExpressionInfo(
      tag.runtimeClass.getName, null, name, s"_FUNC_($arguments) - $usage",
      "", "", "", group, "", "", "built-in")
    val builder: Builder =
      children => build.applyOrElse(children, EulerSketchWrongArguments(name, expected, _: Seq[Expression]))
    (FunctionIdentifier(name), info, builder)
  }

  /**
   * Adds the functions to a session that was started without the extension, for example in a
   * notebook, as temporary functions that last as long as the session. `spark.sql.extensions`
   * is the way to have them in every session, and only there does `DESCRIBE FUNCTION` show
   * their usage. This needs a session in the driver, not a Spark Connect client.
   */
  def register(spark: SparkSession): Unit = {
    // The session's function registry is not public API, and where it hangs off the session
    // changed in Spark 4, so it is found by name.
    val registry =
      try {
        val state = spark.getClass.getMethod("sessionState").invoke(spark)
        state.getClass.getMethod("functionRegistry").invoke(state).asInstanceOf[FunctionRegistry]
      } catch {
        case e: NoSuchMethodException =>
          throw new UnsupportedOperationException(
            "EulerSketchFunctions.register needs a session in the Spark driver. With Spark " +
              "Connect, set spark.sql.extensions on the server instead.", e)
      }
    // Registering by plain name is the one call that means the same on every Spark line: how
    // the registry keys its functions changed in Spark 4.3.
    all.foreach { case (name, _, builder) =>
      registry.createOrReplaceTempFunction(name.funcName, builder, "scala_udf")
    }
  }
}
