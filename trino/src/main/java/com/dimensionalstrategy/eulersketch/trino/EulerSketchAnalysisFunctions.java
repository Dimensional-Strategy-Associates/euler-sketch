package com.dimensionalstrategy.eulersketch.trino;

import static io.trino.spi.block.RowValueBuilder.buildRowValue;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;

import com.dimensionalstrategy.eulersketch.CountBounds;
import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.MannWhitneyResult;
import com.dimensionalstrategy.eulersketch.QuantileWithBounds;
import com.dimensionalstrategy.eulersketch.RankBounds;
import com.dimensionalstrategy.eulersketch.ThresholdTestResult;
import com.dimensionalstrategy.eulersketch.ValueWithBounds;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.SqlRow;
import io.trino.spi.function.Description;
import io.trino.spi.function.ScalarFunction;
import io.trino.spi.function.SqlNullable;
import io.trino.spi.function.SqlType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.StandardTypes;
import io.trino.spi.type.Type;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * The bounds functions, sum and mean, subtraction and the two A/B tests: the scalar functions
 * that the first release added to the original eight. All the arithmetic is the Java core's
 * (see "Bounds, sums and subtraction" and "Two-sample tests" in docs/SPEC.md). A result with
 * several fields is a ROW with the field names of the spec.
 *
 * <p>Trino returns NULL without calling a method when an argument is NULL. The one exception is
 * the two thresholds of {@code euler_sketch_count_between_bounds}, where NULL means no limit.
 */
public final class EulerSketchAnalysisFunctions {
  private static final String PAIR_OF_DOUBLES = "row(lower double,upper double)";
  private static final String PAIR_OF_BIGINTS = "row(lower bigint,upper bigint)";
  private static final String QUANTILE_WITH_BOUNDS =
      "row(value double,value_lower double,value_upper double,rank_lower double,rank_upper double)";
  private static final String VALUE_WITH_BOUNDS = "row(value double,lower double,upper double)";
  private static final String MANN_WHITNEY =
      "row(probability double,probability_lower double,probability_upper double,p_value double)";
  private static final String THRESHOLD_TEST = "row(share_a double,share_b double,p_value double)";

  private static final RowType RANK_BOUNDS_TYPE = row(DOUBLE, "lower", "upper");
  private static final RowType COUNT_BOUNDS_TYPE = row(BIGINT, "lower", "upper");
  private static final RowType QUANTILE_WITH_BOUNDS_TYPE =
      row(DOUBLE, "value", "value_lower", "value_upper", "rank_lower", "rank_upper");
  private static final RowType VALUE_WITH_BOUNDS_TYPE = row(DOUBLE, "value", "lower", "upper");
  private static final RowType MANN_WHITNEY_TYPE =
      row(DOUBLE, "probability", "probability_lower", "probability_upper", "p_value");
  private static final RowType THRESHOLD_TEST_TYPE = row(DOUBLE, "share_a", "share_b", "p_value");

  private EulerSketchAnalysisFunctions() {}

  private static RowType row(Type type, String... names) {
    RowType.Field[] fields = new RowType.Field[names.length];
    for (int i = 0; i < names.length; i++) {
      fields[i] = RowType.field(names[i], type);
    }
    return RowType.rowType(fields);
  }

  /** A row of doubles; an empty optional is a NULL field. */
  private static SqlRow doubles(RowType type, OptionalDouble... values) {
    return buildRowValue(type, fields -> {
      for (int i = 0; i < values.length; i++) {
        BlockBuilder field = fields.get(i);
        if (values[i].isPresent()) {
          DOUBLE.writeDouble(field, values[i].getAsDouble());
        } else {
          field.appendNull();
        }
      }
    });
  }

  private static OptionalDouble of(double value) {
    return OptionalDouble.of(value);
  }

  private static SqlRow valueWithBounds(Optional<ValueWithBounds> result) {
    if (!result.isPresent()) {
      return null;
    }
    ValueWithBounds r = result.get();
    return doubles(VALUE_WITH_BOUNDS_TYPE, of(r.value()), of(r.lower()), of(r.upper()));
  }

  @ScalarFunction("euler_sketch_rank_bounds")
  @Description("The certain range that holds the fraction of an EulerSketch sketch's values at or below a value; NULL if it is empty")
  @SqlNullable
  @SqlType(PAIR_OF_DOUBLES)
  public static SqlRow rankBounds(
      @SqlType(StandardTypes.VARBINARY) Slice sketch, @SqlType(StandardTypes.DOUBLE) double value) {
    SketchOps.checkNotNaN("euler_sketch_rank_bounds", "value", value);
    Optional<RankBounds> r = SketchOps.decode("euler_sketch_rank_bounds", sketch).rankBounds(value);
    return r.isPresent() ? doubles(RANK_BOUNDS_TYPE, of(r.get().lower()), of(r.get().upper())) : null;
  }

  @ScalarFunction("euler_sketch_count_between_bounds")
  @Description("The certain range that holds the number of an EulerSketch sketch's values above low and at or below high; a NULL threshold means no limit on that side")
  @SqlType(PAIR_OF_BIGINTS)
  public static SqlRow countBetweenBounds(
      @SqlType(StandardTypes.VARBINARY) Slice sketch,
      @SqlNullable @SqlType(StandardTypes.DOUBLE) Double low,
      @SqlNullable @SqlType(StandardTypes.DOUBLE) Double high) {
    String name = "euler_sketch_count_between_bounds";
    double from = low == null ? Double.NEGATIVE_INFINITY : low;
    double to = high == null ? Double.POSITIVE_INFINITY : high;
    SketchOps.checkNotNaN(name, "low", from);
    SketchOps.checkNotNaN(name, "high", to);
    if (from > to) {
      throw SketchOps.error(
          name, "invalid_range", "low must not be above high, got " + from + " and " + to, null);
    }
    CountBounds r = SketchOps.decode(name, sketch).countBetweenBounds(from, to);
    return buildRowValue(COUNT_BOUNDS_TYPE, fields -> {
      BIGINT.writeLong(fields.get(0), r.lower());
      BIGINT.writeLong(fields.get(1), r.upper());
    });
  }

  @ScalarFunction("euler_sketch_quantile_with_bounds")
  @Description("The value at quantile q of an EulerSketch sketch with the bounds on its value and on its rank; NULL if it is empty")
  @SqlNullable
  @SqlType(QUANTILE_WITH_BOUNDS)
  public static SqlRow quantileWithBounds(
      @SqlType(StandardTypes.VARBINARY) Slice sketch, @SqlType(StandardTypes.DOUBLE) double q) {
    String name = "euler_sketch_quantile_with_bounds";
    SketchOps.checkQuantile(name, q);
    Optional<QuantileWithBounds> result = SketchOps.decode(name, sketch).quantileWithBounds(q);
    if (!result.isPresent()) {
      return null;
    }
    QuantileWithBounds r = result.get();
    return doubles(
        QUANTILE_WITH_BOUNDS_TYPE,
        of(r.value()), of(r.valueLower()), of(r.valueUpper()), of(r.rankLower()), of(r.rankUpper()));
  }

  @ScalarFunction("euler_sketch_sum")
  @Description("The estimated sum of an EulerSketch sketch's values, within its accuracy and not exact; NULL if it is empty")
  @SqlNullable
  @SqlType(StandardTypes.DOUBLE)
  public static Double sum(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    EulerSketch decoded = SketchOps.decode("euler_sketch_sum", sketch);
    try {
      OptionalDouble value = decoded.sum();
      return value.isPresent() ? Double.valueOf(value.getAsDouble()) : null;
    } catch (ArithmeticException e) {
      throw SketchOps.sumTooLarge("euler_sketch_sum", e);
    }
  }

  @ScalarFunction("euler_sketch_mean")
  @Description("The estimated mean of an EulerSketch sketch's values, within its accuracy and not exact; NULL if it is empty")
  @SqlNullable
  @SqlType(StandardTypes.DOUBLE)
  public static Double mean(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    OptionalDouble value = SketchOps.decode("euler_sketch_mean", sketch).mean();
    return value.isPresent() ? Double.valueOf(value.getAsDouble()) : null;
  }

  @ScalarFunction("euler_sketch_sum_with_bounds")
  @Description("The estimated sum of an EulerSketch sketch's values with bounds that always contain the true sum; NULL if it is empty")
  @SqlNullable
  @SqlType(VALUE_WITH_BOUNDS)
  public static SqlRow sumWithBounds(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    EulerSketch decoded = SketchOps.decode("euler_sketch_sum_with_bounds", sketch);
    try {
      return valueWithBounds(decoded.sumWithBounds());
    } catch (ArithmeticException e) {
      throw SketchOps.sumTooLarge("euler_sketch_sum_with_bounds", e);
    }
  }

  @ScalarFunction("euler_sketch_mean_with_bounds")
  @Description("The estimated mean of an EulerSketch sketch's values with bounds that always contain the true mean; NULL if it is empty")
  @SqlNullable
  @SqlType(VALUE_WITH_BOUNDS)
  public static SqlRow meanWithBounds(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    return valueWithBounds(SketchOps.decode("euler_sketch_mean_with_bounds", sketch).meanWithBounds());
  }

  @ScalarFunction("euler_sketch_subtract")
  @Description("Removes EulerSketch sketch b's counts from sketch a, the inverse of euler_sketch_merge")
  @SqlType(StandardTypes.VARBINARY)
  public static Slice subtract(
      @SqlType(StandardTypes.VARBINARY) Slice a, @SqlType(StandardTypes.VARBINARY) Slice b) {
    EulerSketch from = SketchOps.decode("euler_sketch_subtract", a);
    SketchOps.subtract("euler_sketch_subtract", from, SketchOps.decode("euler_sketch_subtract", b));
    return Slices.wrappedBuffer(from.encode());
  }

  @ScalarFunction("euler_sketch_ab_mann_whitney")
  @Description("The Mann-Whitney test of whether values of EulerSketch sketch a tend to be larger than values of sketch b; NULL if either is empty")
  @SqlNullable
  @SqlType(MANN_WHITNEY)
  public static SqlRow abMannWhitney(
      @SqlType(StandardTypes.VARBINARY) Slice a, @SqlType(StandardTypes.VARBINARY) Slice b) {
    String name = "euler_sketch_ab_mann_whitney";
    EulerSketch first = SketchOps.decode(name, a);
    EulerSketch second = SketchOps.decode(name, b);
    SketchOps.checkFactors(name, first, second);
    Optional<MannWhitneyResult> result;
    try {
      result = first.mannWhitney(second);
    } catch (ArithmeticException e) {
      throw SketchOps.countLimit(name, e);
    }
    if (!result.isPresent()) {
      return null;
    }
    MannWhitneyResult r = result.get();
    return doubles(
        MANN_WHITNEY_TYPE,
        of(r.probability()), of(r.probabilityLower()), of(r.probabilityUpper()), r.pValue());
  }

  @ScalarFunction("euler_sketch_ab_threshold_test")
  @Description("Tests whether the share of values above a threshold differs between two EulerSketch sketches; NULL if either is empty")
  @SqlNullable
  @SqlType(THRESHOLD_TEST)
  public static SqlRow abThresholdTest(
      @SqlType(StandardTypes.VARBINARY) Slice a,
      @SqlType(StandardTypes.VARBINARY) Slice b,
      @SqlType(StandardTypes.DOUBLE) double threshold) {
    String name = "euler_sketch_ab_threshold_test";
    EulerSketch first = SketchOps.decode(name, a);
    EulerSketch second = SketchOps.decode(name, b);
    SketchOps.checkFactors(name, first, second);
    SketchOps.checkNotNaN(name, "threshold", threshold);
    Optional<ThresholdTestResult> result;
    try {
      result = first.thresholdTest(second, threshold);
    } catch (ArithmeticException e) {
      throw SketchOps.countLimit(name, e);
    }
    if (!result.isPresent()) {
      return null;
    }
    ThresholdTestResult r = result.get();
    return doubles(THRESHOLD_TEST_TYPE, of(r.shareA()), of(r.shareB()), r.pValue());
  }
}
