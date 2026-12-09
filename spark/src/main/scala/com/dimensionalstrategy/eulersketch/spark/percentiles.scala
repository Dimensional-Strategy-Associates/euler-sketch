package com.dimensionalstrategy.eulersketch.spark

import com.dimensionalstrategy.eulersketch.LadderEulerSketch
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.analysis.TypeCheckResult
import org.apache.spark.sql.catalyst.analysis.TypeCheckResult.{TypeCheckFailure, TypeCheckSuccess}
import org.apache.spark.sql.catalyst.expressions.{Cast, Expression}
import org.apache.spark.sql.catalyst.expressions.aggregate.{ImperativeAggregate, TypedImperativeAggregate}
import org.apache.spark.sql.catalyst.trees.TernaryLike
import org.apache.spark.sql.catalyst.util.{ArrayData, GenericArrayData}
import org.apache.spark.sql.types._

/**
 * `euler_approx_percentile(value, q [, accuracy_level])` and, with `several`,
 * `euler_approx_percentiles(value, array [, accuracy_level])`: build a sketch from a numeric
 * column and return its quantiles in one call. The result is exactly what
 * `euler_sketch_quantile` or `euler_sketch_quantiles` returns for the sketch `euler_sketch_agg`
 * builds from the same rows, so every rule of those functions carries over.
 *
 * q is a fraction from 0 to 1, never a percentage, and like the level it must be a constant.
 */
case class EulerApproxPercentile(
    child: Expression,
    quantileExpression: Expression,
    accuracyLevelExpression: Expression,
    several: Boolean,
    mutableAggBufferOffset: Int = 0,
    inputAggBufferOffset: Int = 0)
  extends TypedImperativeAggregate[LadderEulerSketch]
  with TernaryLike[Expression] {

  override def prettyName: String =
    if (several) EulerApproxPercentile.SeveralName else EulerApproxPercentile.Name
  override def first: Expression = child
  override def second: Expression = quantileExpression
  override def third: Expression = accuracyLevelExpression
  override def dataType: DataType =
    if (several) ArrayType(DoubleType, containsNull = true) else DoubleType

  /** NULL over no rows, when no value was countable, or for a NULL q. */
  override def nullable: Boolean = true

  override def checkInputDataTypes(): TypeCheckResult = child.dataType match {
    case _: NumericType | NullType =>
      EulerSketchAgg.checkAccuracyLevel(prettyName, accuracyLevelExpression) match {
        case TypeCheckSuccess => checkQuantiles()
        case failure => failure
      }
    case other =>
      TypeCheckFailure(
        s"$prettyName takes a numeric value, got ${other.catalogString} (invalid_value_type)")
  }

  private def checkQuantiles(): TypeCheckResult = {
    val what = if (several) "the array of quantiles" else "q"
    def fail(problem: String) =
      TypeCheckFailure(
        s"$prettyName: $what must be a constant, with every q from 0 to 1, $problem. " +
          "q is a fraction, not a percentage: the median is 0.5 (invalid_quantile)")
    val typed = quantileExpression.dataType match {
      case NullType => true // an untyped NULL, for q or for the array
      case _: NumericType => !several
      case ArrayType(_: NumericType | NullType, _) => several
      case _ => false
    }
    if (!quantileExpression.foldable) {
      fail("not a value that varies by row")
    } else if (!typed) {
      fail(s"got a value of type ${quantileExpression.dataType.catalogString}")
    } else {
      val bad = Option(quantiles).toSeq.flatten.find(q => q != null && !(q >= 0.0 && q <= 1.0))
      bad.map(q => fail(s"got $q")).getOrElse(TypeCheckSuccess)
    }
  }

  /** The constant quantiles, with null for a NULL element; null itself for a NULL argument. */
  @transient private lazy val quantiles: Array[java.lang.Double] =
    if (several) {
      Cast(quantileExpression, ArrayType(DoubleType)).eval() match {
        case null => null
        case array: ArrayData =>
          Array.tabulate[java.lang.Double](array.numElements()) { i =>
            if (array.isNullAt(i)) null else Double.box(array.getDouble(i))
          }
      }
    } else {
      Cast(quantileExpression, DoubleType).eval() match {
        case null => null
        case q => Array(Double.box(q.asInstanceOf[Double]))
      }
    }

  @transient private lazy val accuracyLevel: Int =
    accuracyLevelExpression.eval().asInstanceOf[Number].intValue()

  @transient private lazy val add: (LadderEulerSketch, Any) => Unit =
    EulerSketchAgg.adder(child.dataType)

  override def createAggregationBuffer(): LadderEulerSketch =
    LadderEulerSketch.ofAccuracyLevel(accuracyLevel)

  override def update(buffer: LadderEulerSketch, input: InternalRow): LadderEulerSketch = {
    val value = child.eval(input)
    if (value != null) {
      add(buffer, value)
    }
    buffer
  }

  override def merge(buffer: LadderEulerSketch, other: LadderEulerSketch): LadderEulerSketch = {
    SketchOps.merge(prettyName, buffer, other)
    buffer
  }

  override def eval(buffer: LadderEulerSketch): Any =
    if (buffer.isEmpty || quantiles == null) {
      null
    } else if (several) {
      new GenericArrayData(
        quantiles.map(q => if (q == null) null else SketchOps.quantile(buffer, q)))
    } else {
      SketchOps.quantile(buffer, quantiles(0))
    }

  override def serialize(buffer: LadderEulerSketch): Array[Byte] = buffer.encode()

  override def deserialize(bytes: Array[Byte]): LadderEulerSketch = LadderEulerSketch.decode(bytes)

  override def withNewMutableAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(mutableAggBufferOffset = newOffset)

  override def withNewInputAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(inputAggBufferOffset = newOffset)

  override protected def withNewChildrenInternal(
      newFirst: Expression, newSecond: Expression, newThird: Expression): EulerApproxPercentile =
    copy(child = newFirst, quantileExpression = newSecond, accuracyLevelExpression = newThird)
}

object EulerApproxPercentile {
  val Name = "euler_approx_percentile"
  val SeveralName = "euler_approx_percentiles"
}
