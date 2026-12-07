package com.dimensionalstrategy.eulersketch.spark

import org.apache.spark.sql.catalyst.analysis.TypeCheckResult
import org.apache.spark.sql.catalyst.analysis.TypeCheckResult.TypeCheckFailure
import org.apache.spark.sql.catalyst.expressions.{BinaryExpression, Expression, ImplicitCastInputTypes, UnaryExpression, Unevaluable}
import org.apache.spark.sql.catalyst.expressions.codegen.CodegenFallback
import org.apache.spark.sql.catalyst.util.{ArrayData, GenericArrayData}
import org.apache.spark.sql.types._
import org.apache.spark.unsafe.types.UTF8String

// The eight scalar functions. Each returns NULL when any argument is NULL, which the Unary and
// Binary base classes do before nullSafeEval is called, and each raises an error for sketch
// bytes a reader must reject. An untyped NULL argument is accepted like any other NULL.

/** `euler_sketch_merge(a, b)`: merges two sketches, at the coarser scaling factor. */
case class EulerSketchMerge(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_merge"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, BinaryType)
  override def dataType: DataType = BinaryType

  override protected def nullSafeEval(a: Any, b: Any): Any = {
    val into = SketchOps.decode(prettyName, a.asInstanceOf[Array[Byte]])
    SketchOps.merge(prettyName, into, SketchOps.decode(prettyName, b.asInstanceOf[Array[Byte]]))
    into.encode()
  }

  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchMerge =
    copy(left = newLeft, right = newRight)
}

/** `euler_sketch_quantile(sketch, q)`: the value at quantile q, or NULL for an empty sketch. */
case class EulerSketchQuantile(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_quantile"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, DoubleType)
  override def dataType: DataType = DoubleType
  override def nullable: Boolean = true

  override protected def nullSafeEval(sketch: Any, q: Any): Any = {
    SketchOps.checkQuantile(prettyName, q.asInstanceOf[Double])
    SketchOps.quantile(
      SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]), q.asInstanceOf[Double])
  }

  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchQuantile =
    copy(left = newLeft, right = newRight)
}

/**
 * `euler_sketch_quantiles(sketch, array)`: several quantiles in one decode. The result has the
 * input array's length and order, with NULL where the input has NULL and, for an empty sketch,
 * NULL everywhere. One invalid q fails the whole call, even on an empty sketch.
 */
case class EulerSketchQuantiles(left: Expression, right: Expression)
  extends BinaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_quantiles"
  override def inputTypes: Seq[DataType] = Seq(BinaryType, ArrayType(DoubleType))
  override def dataType: DataType = ArrayType(DoubleType, containsNull = true)

  override protected def nullSafeEval(sketch: Any, array: Any): Any = {
    val qs = array.asInstanceOf[ArrayData]
    val n = qs.numElements()
    var i = 0
    while (i < n) {
      if (!qs.isNullAt(i)) {
        SketchOps.checkQuantile(prettyName, qs.getDouble(i))
      }
      i += 1
    }
    val decoded = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]])
    val out = new Array[Any](n)
    i = 0
    while (i < n) {
      out(i) = if (qs.isNullAt(i)) null else SketchOps.quantile(decoded, qs.getDouble(i))
      i += 1
    }
    new GenericArrayData(out)
  }

  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchQuantiles =
    copy(left = newLeft, right = newRight)
}

/** `euler_sketch_count(sketch)`: the total number of values counted. */
case class EulerSketchCount(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_count"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = LongType

  override protected def nullSafeEval(sketch: Any): Any =
    SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).count()

  override protected def withNewChildInternal(newChild: Expression): EulerSketchCount =
    copy(child = newChild)
}

/** `euler_sketch_accuracy(sketch)`: the relative accuracy α, such as 0.0099997 at level 5. */
case class EulerSketchAccuracy(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_accuracy"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = DoubleType

  override protected def nullSafeEval(sketch: Any): Any =
    SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).relativeAccuracy()

  override protected def withNewChildInternal(newChild: Expression): EulerSketchAccuracy =
    copy(child = newChild)
}

/**
 * `euler_sketch_accuracy_level(sketch)`: the accuracy level, 1 to 16, or NULL for a sketch whose
 * scaling factor is not a power of two, which has no level. The level is not the scaling factor.
 */
case class EulerSketchAccuracyLevel(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_accuracy_level"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = IntegerType
  override def nullable: Boolean = true

  override protected def nullSafeEval(sketch: Any): Any = {
    val level = SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).accuracyLevel()
    if (level.isPresent) level.getAsInt else null
  }

  override protected def withNewChildInternal(newChild: Expression): EulerSketchAccuracyLevel =
    copy(child = newChild)
}

/** `euler_sketch_to_text(sketch)`: the canonical bytes in Base64, on one line. */
case class EulerSketchToText(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_to_text"
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = StringType

  override protected def nullSafeEval(sketch: Any): Any =
    UTF8String.fromString(
      SketchOps.decode(prettyName, sketch.asInstanceOf[Array[Byte]]).toText())

  override protected def withNewChildInternal(newChild: Expression): EulerSketchToText =
    copy(child = newChild)
}

/** `euler_sketch_from_text(text)`: reads a sketch from its text form, as canonical bytes. */
case class EulerSketchFromText(child: Expression)
  extends UnaryExpression with ImplicitCastInputTypes with CodegenFallback {

  override def prettyName: String = "euler_sketch_from_text"
  override def inputTypes: Seq[DataType] = Seq(StringType)
  override def dataType: DataType = BinaryType

  override protected def nullSafeEval(text: Any): Any =
    SketchOps.fromText(prettyName, text.asInstanceOf[UTF8String].toString).encode()

  override protected def withNewChildInternal(newChild: Expression): EulerSketchFromText =
    copy(child = newChild)
}

/**
 * Stands in for a call with the wrong number of arguments, so the mistake is reported as an
 * ordinary analysis error on every Spark version.
 */
case class EulerSketchWrongArguments(name: String, expected: String, children: Seq[Expression])
  extends Expression with Unevaluable {

  override def prettyName: String = name
  override def dataType: DataType = NullType
  override def nullable: Boolean = true

  override def checkInputDataTypes(): TypeCheckResult =
    TypeCheckFailure(s"$name takes $expected, got ${children.length} (wrong_argument_count)")

  override protected def withNewChildrenInternal(
      newChildren: IndexedSeq[Expression]): EulerSketchWrongArguments =
    copy(children = newChildren)
}
