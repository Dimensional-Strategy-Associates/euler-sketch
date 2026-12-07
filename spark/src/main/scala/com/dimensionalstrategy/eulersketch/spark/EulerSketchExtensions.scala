package com.dimensionalstrategy.eulersketch.spark

import org.apache.spark.sql.{SparkSession, SparkSessionExtensions}
import org.apache.spark.sql.catalyst.FunctionIdentifier
import org.apache.spark.sql.catalyst.analysis.FunctionRegistry
import org.apache.spark.sql.catalyst.expressions.{Expression, ExpressionInfo}

/**
 * Adds the ten `euler_sketch_` functions to every session:
 *
 * {{{
 * spark.sql.extensions=com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions
 * }}}
 */
class EulerSketchExtensions extends (SparkSessionExtensions => Unit) {
  override def apply(extensions: SparkSessionExtensions): Unit =
    EulerSketchFunctions.all.foreach(extensions.injectFunction)
}

/** The ten SQL functions, and a way to add them to a session that is already running. */
object EulerSketchFunctions {
  private type Builder = Seq[Expression] => Expression
  private type Description = (FunctionIdentifier, ExpressionInfo, Builder)

  private val AccuracyLevelNote =
    " accuracy_level is a whole number from 1 to 16 and defaults to 5 (about 1%); each level is" +
      " twice as accurate as the one before. It is not a scaling factor: level 16 is about 0.0005%."

  /** One entry per function, in the order of the table in docs/SPEC.md. */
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
      "1 argument") { case Seq(text) => EulerSketchFromText(text) }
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
