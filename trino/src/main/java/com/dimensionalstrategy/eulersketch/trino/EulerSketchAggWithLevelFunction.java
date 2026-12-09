package com.dimensionalstrategy.eulersketch.trino;

import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.function.AggregationFunction;
import io.trino.spi.function.AggregationState;
import io.trino.spi.function.BlockIndex;
import io.trino.spi.function.BlockPosition;
import io.trino.spi.function.CombineFunction;
import io.trino.spi.function.Description;
import io.trino.spi.function.InputFunction;
import io.trino.spi.function.LiteralParameters;
import io.trino.spi.function.OutputFunction;
import io.trino.spi.function.SqlNullable;
import io.trino.spi.function.SqlType;
import io.trino.spi.function.TypeParameter;
import io.trino.spi.type.Int128;
import io.trino.spi.type.StandardTypes;
import io.trino.spi.type.Type;
import java.math.BigInteger;

/**
 * {@code euler_sketch_agg(value, accuracy_level)}: the two-argument form of
 * {@link EulerSketchAggFunction}.
 *
 * <p>The level is an accuracy level, a whole number from 1 to 16, never a scaling factor m:
 * level L means m = 2^(L − 1), so 16 asks for about 0.0005%, not for m = 16.
 *
 * <p>A Trino function sees row values, never whether an argument was written as a constant. So
 * the level is checked as each row arrives: NULL or a number outside 1 to 16 fails the query,
 * and so do two rows of one group that disagree, on one worker or on two. A column whose rows
 * all agree within each group is accepted, which is the one allowance docs/SPEC.md makes for
 * Trino.
 *
 * <p>The level arrives as a block and a position, not as a number, because that is the only
 * form in which Trino hands an aggregate a NULL argument: a NULL level must fail, not skip the
 * row.
 */
@AggregationFunction("euler_sketch_agg")
@Description("Builds an EulerSketch quantile sketch from a numeric column at an accuracy level from 1 (about 16%) to 16 (about 0.0005%); the level is not the scaling factor m")
public final class EulerSketchAggWithLevelFunction {
  private static final String NAME = EulerSketchAggFunction.NAME;

  private EulerSketchAggWithLevelFunction() {}

  @InputFunction
  public static void tinyint(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.TINYINT) long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addLong(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value);
  }

  @InputFunction
  public static void smallint(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.SMALLINT) long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addLong(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value);
  }

  @InputFunction
  public static void integer(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.INTEGER) long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addLong(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value);
  }

  @InputFunction
  public static void bigint(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.BIGINT) long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addLong(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value);
  }

  @InputFunction
  public static void real(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.REAL) long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addDouble(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), EulerSketchAggFunction.realOf(value));
  }

  @InputFunction
  public static void doublePrecision(
      @AggregationState BuildState state,
      @SqlType(StandardTypes.DOUBLE) double value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addDouble(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void shortDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState BuildState state,
      @SqlType("decimal(p,s)") long value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addDecimal(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), BigInteger.valueOf(value), type);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void longDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState BuildState state,
      @SqlType("decimal(p,s)") Int128 value,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int position) {
    EulerSketchAggFunction.addDecimal(NAME, state, EulerSketchAggFunction.levelAt(NAME, level, position), value.toBigInteger(), type);
  }

  @CombineFunction
  public static void combine(
      @AggregationState BuildState state, @AggregationState BuildState other) {
    EulerSketchAggFunction.combine(state, other);
  }

  @OutputFunction(StandardTypes.VARBINARY)
  public static void output(@AggregationState BuildState state, BlockBuilder out) {
    EulerSketchAggFunction.output(state, out);
  }
}
