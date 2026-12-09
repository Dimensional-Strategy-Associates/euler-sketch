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
 * {@code euler_approx_percentiles(value, array, accuracy_level)}: the form of {@link EulerApproxPercentilesFunction} that takes an accuracy level.
 *
 * <p>The result is exactly what {@code euler_sketch_quantiles} returns for the sketch
 * {@code euler_sketch_agg} builds from the same rows. The shared steps, and how q is checked row
 * by row, are in {@link Percentiles}. There is one input method per numeric type, so Trino never
 * casts a value, and one class per number of arguments, as for {@link EulerSketchAggFunction}.
 */
@AggregationFunction("euler_approx_percentiles")
@Description("Builds an EulerSketch sketch and returns the values at several quantiles of a numeric column, from one sketch at an accuracy level from 1 (about 16%) to 16 (about 0.0005%); the level is not the scaling factor m; q is a fraction from 0 to 1")
public final class EulerApproxPercentilesWithLevelFunction {
  private static final String NAME = Percentiles.SEVERAL;

  private EulerApproxPercentilesWithLevelFunction() {}

  @InputFunction
  public static void tinyint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.TINYINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, accuracyLevel, value);
  }

  @InputFunction
  public static void smallint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.SMALLINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, accuracyLevel, value);
  }

  @InputFunction
  public static void integer(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.INTEGER) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, accuracyLevel, value);
  }

  @InputFunction
  public static void bigint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.BIGINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, accuracyLevel, value);
  }

  @InputFunction
  public static void real(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.REAL) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDouble(NAME, percentile, accuracyLevel, EulerSketchAggFunction.realOf(value));
  }

  @InputFunction
  public static void doublePrecision(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.DOUBLE) double value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDouble(NAME, percentile, accuracyLevel, value);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void shortDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState PercentileState state,
      @SqlType("decimal(p,s)") long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDecimal(NAME, percentile, accuracyLevel, BigInteger.valueOf(value), type);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void longDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState PercentileState state,
      @SqlType("decimal(p,s)") Int128 value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition,
      @SqlNullable @BlockPosition @SqlType(StandardTypes.INTEGER) ValueBlock level,
      @BlockIndex int levelPosition) {
    int accuracyLevel = EulerSketchAggFunction.levelAt(NAME, level, levelPosition);
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDecimal(NAME, percentile, accuracyLevel, value.toBigInteger(), type);
  }

  @CombineFunction
  public static void combine(
      @AggregationState PercentileState state, @AggregationState PercentileState other) {
    Percentiles.combine(NAME, state, other);
  }

  /** NULL over no rows, when no value was countable, or for a NULL array. */
  @OutputFunction("array(double)")
  public static void output(@AggregationState PercentileState state, BlockBuilder out) {
    Percentiles.outputSeveral(state, out);
  }
}
