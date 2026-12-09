package com.dimensionalstrategy.eulersketch.spark

import java.nio.ByteBuffer

import com.dimensionalstrategy.eulersketch.{EulerSketch, LadderEulerSketch}
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.analysis.TypeCheckResult
import org.apache.spark.sql.catalyst.analysis.TypeCheckResult.{TypeCheckFailure, TypeCheckSuccess}
import org.apache.spark.sql.catalyst.expressions.{Expression, ImplicitCastInputTypes, Literal}
import org.apache.spark.sql.catalyst.expressions.aggregate.{ImperativeAggregate, TypedImperativeAggregate}
import org.apache.spark.sql.catalyst.trees.{BinaryLike, UnaryLike}
import org.apache.spark.sql.types._

/**
 * `euler_sketch_agg(value [, accuracy_level])`: builds a sketch from a numeric column.
 *
 * The sketch lives in memory as an object for the whole of a partition and is turned into bytes
 * only between stages, as `approx_percentile` does with its digest.
 *
 * The second argument is an accuracy level, a whole number from 1 to 16, never a scaling factor
 * m: level L means m = 2^(L − 1), and level 5 (about 1%) is the default.
 */
case class EulerSketchAgg(
    child: Expression,
    accuracyLevelExpression: Expression,
    mutableAggBufferOffset: Int = 0,
    inputAggBufferOffset: Int = 0)
  extends TypedImperativeAggregate[LadderEulerSketch]
  with BinaryLike[Expression] {

  def this(child: Expression) =
    this(child, Literal(LadderEulerSketch.DEFAULT_ACCURACY_LEVEL), 0, 0)

  override def prettyName: String = EulerSketchAgg.Name
  override def left: Expression = child
  override def right: Expression = accuracyLevelExpression
  override def dataType: DataType = BinaryType
  /** NULL over no rows, or when no value was countable. */
  override def nullable: Boolean = true

  override def checkInputDataTypes(): TypeCheckResult = child.dataType match {
    case _: NumericType | NullType =>
      EulerSketchAgg.checkAccuracyLevel(EulerSketchAgg.Name, accuracyLevelExpression)
    case other =>
      TypeCheckFailure(
        s"${EulerSketchAgg.Name} takes a numeric value, got ${other.catalogString} (invalid_value_type)")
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
    SketchOps.merge(EulerSketchAgg.Name, buffer, other)
    buffer
  }

  override def eval(buffer: LadderEulerSketch): Any =
    if (buffer.isEmpty) null else buffer.encode()

  override def serialize(buffer: LadderEulerSketch): Array[Byte] = buffer.encode()

  override def deserialize(bytes: Array[Byte]): LadderEulerSketch = LadderEulerSketch.decode(bytes)

  override def withNewMutableAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(mutableAggBufferOffset = newOffset)

  override def withNewInputAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(inputAggBufferOffset = newOffset)

  override protected def withNewChildrenInternal(
      newLeft: Expression, newRight: Expression): EulerSketchAgg =
    copy(child = newLeft, accuracyLevelExpression = newRight)
}

object EulerSketchAgg {
  val Name = "euler_sketch_agg"

  /**
   * Adds one non-NULL value through the core's typed adds. Whole numbers and decimals are
   * converted to doubles by the library itself, never by a Spark cast (see "Numeric inputs" in
   * docs/SPEC.md); a float widens to a double exactly.
   */
  private[spark] def adder(dataType: DataType): (LadderEulerSketch, Any) => Unit = dataType match {
    case ByteType => (s, v) => s.addLong(v.asInstanceOf[Byte].toLong)
    case ShortType => (s, v) => s.addLong(v.asInstanceOf[Short].toLong)
    case IntegerType => (s, v) => s.addLong(v.asInstanceOf[Int].toLong)
    case LongType => (s, v) => s.addLong(v.asInstanceOf[Long])
    case FloatType => (s, v) => s.add(v.asInstanceOf[Float].toDouble)
    case DoubleType => (s, v) => s.add(v.asInstanceOf[Double])
    case _: DecimalType => (s, v) => s.addDecimal(v.asInstanceOf[Decimal].toJavaBigDecimal)
    // A column of nothing but NULL: there is never a value to add.
    case _ => (_, _) => ()
  }

  /** The level must be a constant whole number from 1 to 16; anything else fails the query. */
  private[spark] def checkAccuracyLevel(name: String, level: Expression): TypeCheckResult = {
    def fail(problem: String) =
      TypeCheckFailure(
        s"$name: accuracy_level must be a constant whole number from 1 to 16, $problem. " +
          "It is an accuracy level, not a scaling factor: level 5 is about 1% and level 16 " +
          "about 0.0005% (invalid_accuracy_level)")
    if (!level.foldable) {
      fail("not a value that varies by row")
    } else {
      level.dataType match {
        case ByteType | ShortType | IntegerType | LongType | NullType =>
          level.eval() match {
            case null => fail("got NULL")
            case n: Number
                if n.longValue() >= LadderEulerSketch.MIN_ACCURACY_LEVEL
                  && n.longValue() <= LadderEulerSketch.MAX_ACCURACY_LEVEL =>
              TypeCheckSuccess
            case other => fail(s"got $other")
          }
        case other => fail(s"got a value of type ${other.catalogString}")
      }
    }
  }
}

/**
 * `euler_sketch_merge_agg(sketch)`: merges stored sketches, for example daily into monthly.
 *
 * NULL sketches are skipped, and no rows or only NULLs give NULL. Otherwise the result has the
 * coarsest scaling factor that went in, even when every input was empty.
 */
case class EulerSketchMergeAgg(
    child: Expression,
    mutableAggBufferOffset: Int = 0,
    inputAggBufferOffset: Int = 0)
  extends TypedImperativeAggregate[MergeState]
  with UnaryLike[Expression]
  with ImplicitCastInputTypes {

  def this(child: Expression) = this(child, 0, 0)

  override def prettyName: String = EulerSketchMergeAgg.Name
  override def inputTypes: Seq[DataType] = Seq(BinaryType)
  override def dataType: DataType = BinaryType
  override def nullable: Boolean = true

  override def createAggregationBuffer(): MergeState = new MergeState

  override def update(buffer: MergeState, input: InternalRow): MergeState = {
    val value = child.eval(input)
    if (value != null) {
      buffer.add(SketchOps.decode(EulerSketchMergeAgg.Name, value.asInstanceOf[Array[Byte]]))
    }
    buffer
  }

  override def merge(buffer: MergeState, other: MergeState): MergeState = {
    buffer.addAll(other)
    buffer
  }

  override def eval(buffer: MergeState): Any =
    if (buffer.sketch == null) null else buffer.sketch.encode()

  override def serialize(buffer: MergeState): Array[Byte] = buffer.toBytes

  override def deserialize(bytes: Array[Byte]): MergeState = MergeState.fromBytes(bytes)

  override def withNewMutableAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(mutableAggBufferOffset = newOffset)

  override def withNewInputAggBufferOffset(newOffset: Int): ImperativeAggregate =
    copy(inputAggBufferOffset = newOffset)

  override protected def withNewChildInternal(newChild: Expression): EulerSketchMergeAgg =
    copy(child = newChild)
}

object EulerSketchMergeAgg {
  val Name = "euler_sketch_merge_agg"
}

/**
 * What `euler_sketch_merge_agg` has seen so far: the merged sketch, or none yet, and every
 * distinct scaling factor that went in.
 *
 * The factors are kept so that the result never depends on row order. Merging 4 with 2 and then
 * 6 would succeed, since 2 divides both, while 4 with 6 first would fail; remembering 4 makes
 * both orders fail alike. Factors that all divide one another form a chain of at most 16, so the
 * list stays tiny, and ladder sketches, the only kind the connectors build, always pass.
 */
private[spark] final class MergeState {
  var sketch: EulerSketch = _
  private var factors: Array[Int] = Array.emptyIntArray

  /** Takes ownership of `other`, which must not be used again by the caller. */
  def add(other: EulerSketch): Unit = {
    note(other.scalingFactor())
    if (sketch == null) {
      sketch = other
    } else {
      SketchOps.merge(EulerSketchMergeAgg.Name, sketch, other)
    }
  }

  def addAll(other: MergeState): Unit =
    if (other.sketch != null) {
      other.factors.foreach(note)
      if (sketch == null) {
        sketch = other.sketch
      } else {
        SketchOps.merge(EulerSketchMergeAgg.Name, sketch, other.sketch)
      }
    }

  private def note(m: Int): Unit =
    if (!factors.contains(m)) {
      factors.find(f => f % m != 0 && m % f != 0).foreach { f =>
        throw new EulerSketchFunctionException(
          EulerSketchMergeAgg.Name,
          "incompatible_factors",
          s"cannot merge scaling factors $f and $m: neither divides the other",
          null)
      }
      factors = factors :+ m
    }

  /**
   * The state between stages: nothing at all when no sketch went in, otherwise the factor list
   * and then the sketch in its own format. These bytes never leave the query.
   */
  def toBytes: Array[Byte] =
    if (sketch == null) {
      Array.emptyByteArray
    } else {
      val encoded = sketch.encode()
      val out = ByteBuffer.allocate(4 + 4 * factors.length + encoded.length)
      out.putInt(factors.length)
      factors.foreach(f => out.putInt(f))
      out.put(encoded)
      out.array()
    }
}

private[spark] object MergeState {
  def fromBytes(bytes: Array[Byte]): MergeState = {
    val state = new MergeState
    if (bytes.length > 0) {
      val in = ByteBuffer.wrap(bytes)
      state.factors = Array.fill(in.getInt())(in.getInt())
      val encoded = new Array[Byte](in.remaining())
      in.get(encoded)
      state.sketch = EulerSketch.decode(encoded)
    }
    state
  }
}
