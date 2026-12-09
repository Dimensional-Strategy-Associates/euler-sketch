package com.dimensionalstrategy.eulersketch.spark

import com.dimensionalstrategy.eulersketch.ValueWithBounds
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{BinaryExpression, Expression, ImplicitCastInputTypes, TernaryExpression, UnaryExpression}
import org.apache.spark.sql.catalyst.expressions.codegen.CodegenFallback
import org.apache.spark.sql.types._

// The bounds functions, sum and mean, subtraction and the two A/B tests: the scalar functions
// that the first release added to the original eight. All the arithmetic is the Java core's
// (see "Bounds, sums and subtraction" and "Two-sample tests" in docs/SPEC.md). A result with
// several fields is a struct with the field names of the spec.

private[spark] object Results {
  private def doubles(names: String*): StructType =
    StructType(names.map(StructField(_, DoubleType, nullable = false)))

  val RankBounds: StructType = doubles("lower", "upper")
  val CountBounds: StructType = StructType(Seq(
    StructField("lower", LongType, nullable = false),
    StructField("upper", LongType, nullable = false)))
  val QuantileWithBounds: StructType =
    doubles("value", "value_lower", "value_upper", "rank_lower", "rank_upper")
  val ValueWithBounds: StructType = doubles("value", "lower", "upper")
  val MannWhitney: StructType =
    doubles("probability", "probability_lower", "probability_upper")
      .add("p_value", DoubleType, nullable = true)
  val ThresholdTest: StructType =
    doubles("share_a", "share_b").add("p_value", DoubleType, nullable = true)

  def valueWithBounds(r: java.util.Optional[ValueWithBounds]): Any =
    if (r.isPresent) InternalRow(r.get.value(), r.get.lower(), r.get.upper()) else null

  def optional(v: java.util.OptionalDouble): Any = if (v.isPresent) v.getAsDouble else null
}

/**
 * `euler_sketch_rank_bounds(sketch, value)`: the certain range that holds the fraction of
 * values at or below `value`, or NULL for an empty sketch. A NaN value is an error.
 */
case class EulerSketchRankBounds(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_rank_bounds"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, DoubleType)
  override def dataType: DataType = Results.RankBounds
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any, value: Any): Any = {
    SketchOps.checkNotNaN(prettyName, "value", value.asInstanceOf[Double])
    val r = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
      .rankBounds(value.asInstanceOf[Double])
    if (r.isPresent) InternalRow(r.get.lower(), r.get.upper()) else null
  }
  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchRankBounds =
    copy(left = newLeft, right = newRight)
}

/**
 * `euler_sketch_count_between_bounds(sketch, low, high)`: the certain range that holds the
 * number of values above `low` and at or below `high`. A NULL threshold means no limit on that
 * side, the one place where a NULL argument does not give NULL; a NULL sketch still does. An
 * empty sketch gives 0 and 0. A NaN threshold, or `low` above `high`, is an error.
 */
case class EulerSketchCountBetweenBounds(first: Expression, second: Expression, third: Expression)
  extends TernaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_count_between_bounds"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, DoubleType, DoubleType)
  override def dataType: DataType = Results.CountBounds
  override def nullable: Boolean = true
  override def eval(input: InternalRow): Any = {
    val sketch = first.eval(input)
    if (sketch == null) {
      null
    } else {
      val low = second.eval(input) match {
        case null => Double.NegativeInfinity
        case v => v.asInstanceOf[Double]
      }
      val high = third.eval(input) match {
        case null => Double.PositiveInfinity
        case v => v.asInstanceOf[Double]
      }
      SketchOps.checkNotNaN(prettyName, "low", low)
      SketchOps.checkNotNaN(prettyName, "high", high)
      if (low > high) {
        throw new EulerSketchFunctionException(
          prettyName, "invalid_range", s"low must not be above high, got $low and $high", null)
      }
      val r = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
        .countBetweenBounds(low, high)
      InternalRow(r.lower(), r.upper())
    }
  }
  override protected def withNewChildrenInternal(
      newFirst: Expression, newSecond: Expression, newThird: Expression)
      : EulerSketchCountBetweenBounds =
    copy(first = newFirst, second = newSecond, third = newThird)
}

/**
 * `euler_sketch_quantile_with_bounds(sketch, q)`: the value `euler_sketch_quantile` returns,
 * with the bounds on that value and on its rank, or NULL for an empty sketch.
 */
case class EulerSketchQuantileWithBounds(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_quantile_with_bounds"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, DoubleType)
  override def dataType: DataType = Results.QuantileWithBounds
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any, q: Any): Any = {
    SketchOps.checkQuantile(prettyName, q.asInstanceOf[Double])
    val r = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
      .quantileWithBounds(q.asInstanceOf[Double])
    if (r.isPresent) {
      InternalRow(
        r.get.value(), r.get.valueLower(), r.get.valueUpper(), r.get.rankLower(), r.get.rankUpper())
    } else {
      null
    }
  }
  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchQuantileWithBounds =
    copy(left = newLeft, right = newRight)
}

/**
 * `euler_sketch_sum(sketch)`: the estimated sum of the values, or NULL for an empty sketch. It
 * is an estimate within the sketch's accuracy, not an exact total, and an error when it is too
 * large for a double.
 */
case class EulerSketchSum(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_sum"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = DoubleType
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any): Any = {
    val decoded = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
    Results.optional(SketchOps.summing(prettyName)(decoded.sum()))
  }
  override protected def withNewChildInternal(newChild: Expression): EulerSketchSum =
    copy(child = newChild)
}

/** `euler_sketch_mean(sketch)`: the estimated mean of the values, or NULL for an empty sketch. */
case class EulerSketchMean(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_mean"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = DoubleType
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any): Any =
    Results.optional(SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).mean())
  override protected def withNewChildInternal(newChild: Expression): EulerSketchMean =
    copy(child = newChild)
}

/**
 * `euler_sketch_sum_with_bounds(sketch)`: the estimated sum with bounds that always contain the
 * true sum, or NULL for an empty sketch. An error when the sum or a bound is too large for a
 * double.
 */
case class EulerSketchSumWithBounds(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_sum_with_bounds"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = Results.ValueWithBounds
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any): Any = {
    val decoded = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
    Results.valueWithBounds(SketchOps.summing(prettyName)(decoded.sumWithBounds()))
  }
  override protected def withNewChildInternal(newChild: Expression): EulerSketchSumWithBounds =
    copy(child = newChild)
}

/**
 * `euler_sketch_mean_with_bounds(sketch)`: the estimated mean with bounds that always contain
 * the true mean, or NULL for an empty sketch.
 */
case class EulerSketchMeanWithBounds(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_mean_with_bounds"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = Results.ValueWithBounds
  override def nullable: Boolean = true
  override protected def nullSafeEval(sketch: Any): Any =
    Results.valueWithBounds(
      SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).meanWithBounds())
  override protected def withNewChildInternal(newChild: Expression): EulerSketchMeanWithBounds =
    copy(child = newChild)
}

/**
 * `euler_sketch_subtract(a, b)`: removes sketch b's counts from sketch a, the inverse of
 * `euler_sketch_merge`, at the coarser scaling factor. An error when the factors do not divide
 * one another or a count would go below zero.
 */
case class EulerSketchSubtract(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_subtract"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, BinaryType)
  override def dataType: DataType = BinaryType
  override protected def nullSafeEval(a: Any, b: Any): Any = {
    val from = SketchOps.decode(prettyName, a.asInstanceOf[Array[Byte]])
    SketchOps.subtract(prettyName, from, SketchOps.decode(prettyName, b.asInstanceOf[Array[Byte]]))
    from.encode()
  }
  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchSubtract =
    copy(left = newLeft, right = newRight)
}

/**
 * `euler_sketch_ab_mann_whitney(a, b)`: the Mann-Whitney test of whether values of sketch a
 * tend to be larger than values of sketch b. NULL when either sketch is empty; the `p_value`
 * field alone is NULL when every value of both is in one bucket.
 */
case class EulerSketchAbMannWhitney(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_ab_mann_whitney"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, BinaryType)
  override def dataType: DataType = Results.MannWhitney
  override def nullable: Boolean = true
  override protected def nullSafeEval(a: Any, b: Any): Any = {
    val first = SketchOps.decode(prettyName, a.asInstanceOf[Array[Byte]])
    val second = SketchOps.decode(prettyName, b.asInstanceOf[Array[Byte]])
    val r = SketchOps.comparing(prettyName)(first.mannWhitney(second))
    if (r.isPresent) {
      InternalRow(
        r.get.probability(), r.get.probabilityLower(), r.get.probabilityUpper(),
        Results.optional(r.get.pValue()))
    } else {
      null
    }
  }
  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchAbMannWhitney =
    copy(left = newLeft, right = newRight)
}

/**
 * `euler_sketch_ab_threshold_test(a, b, threshold)`: tests whether the share of values above
 * `threshold` differs between the two sketches. NULL when either sketch is empty; the `p_value`
 * field alone is NULL when every value of both is on one side of the split. A NaN threshold is
 * an error.
 */
case class EulerSketchAbThresholdTest(first: Expression, second: Expression, third: Expression)
  extends TernaryExpression with ImplicitCastInputTypes with CodegenFallback {
  override def prettyName: String = "euler_sketch_ab_threshold_test"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, BinaryType, DoubleType)
  override def dataType: DataType = Results.ThresholdTest
  override def nullable: Boolean = true
  override protected def nullSafeEval(a: Any, b: Any, threshold: Any): Any = {
    val sketchA = SketchOps.decode(prettyName, a.asInstanceOf[Array[Byte]])
    val sketchB = SketchOps.decode(prettyName, b.asInstanceOf[Array[Byte]])
    val x = threshold.asInstanceOf[Double]
    // The factors are checked before the threshold, as the core does.
    if (sketchA.scalingFactor() % sketchB.scalingFactor() == 0
        || sketchB.scalingFactor() % sketchA.scalingFactor() == 0) {
      SketchOps.checkNotNaN(prettyName, "threshold", x)
    }
    val r = SketchOps.comparing(prettyName)(sketchA.thresholdTest(sketchB, x))
    if (r.isPresent) {
      InternalRow(r.get.shareA(), r.get.shareB(), Results.optional(r.get.pValue()))
    } else {
      null
    }
  }
  override protected def withNewChildrenInternal(
      newFirst: Expression, newSecond: Expression, newThird: Expression)
      : EulerSketchAbThresholdTest =
    copy(first = newFirst, second = newSecond, third = newThird)
}
