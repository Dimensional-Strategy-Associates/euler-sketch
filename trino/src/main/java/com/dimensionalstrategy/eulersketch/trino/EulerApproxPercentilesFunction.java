package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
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
 * {@code euler_approx_percentiles(value, array)}: builds a sketch from a numeric column and returns several of its quantiles in one call, at the default accuracy level.
 *
 * <p>The result is exactly what {@code euler_sketch_quantiles} returns for the sketch
 * {@code euler_sketch_agg} builds from the same rows. The shared steps, and how q is checked row
 * by row, are in {@link Percentiles}. There is one input method per numeric type, so Trino never
 * casts a value, and one class per number of arguments, as for {@link EulerSketchAggFunction}.
 */
@AggregationFunction("euler_approx_percentiles")
@Description("Builds an EulerSketch sketch and returns the values at several quantiles of a numeric column, from one sketch at accuracy level 5, about 1%; q is a fraction from 0 to 1")
public final class EulerApproxPercentilesFunction {
  private static final String NAME = Percentiles.SEVERAL;

  private EulerApproxPercentilesFunction() {}

  @InputFunction
  public static void tinyint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.TINYINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void smallint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.SMALLINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void integer(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.INTEGER) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void bigint(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.BIGINT) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addLong(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void real(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.REAL) long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDouble(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, EulerSketchAggFunction.realOf(value));
  }

  @InputFunction
  public static void doublePrecision(
      @AggregationState PercentileState state,
      @SqlType(StandardTypes.DOUBLE) double value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDouble(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void shortDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState PercentileState state,
      @SqlType("decimal(p,s)") long value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDecimal(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, BigInteger.valueOf(value), type);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void longDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState PercentileState state,
      @SqlType("decimal(p,s)") Int128 value,
      @SqlNullable @BlockPosition @SqlType("array(double)") ValueBlock q,
      @BlockIndex int qPosition) {
    Percentile percentile = Percentiles.several(state, q, qPosition);
    EulerSketchAggFunction.addDecimal(NAME, percentile, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value.toBigInteger(), type);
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
