package com.dimensionalstrategy.eulersketch.trino;

import static io.trino.spi.type.IntegerType.INTEGER;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import io.airlift.slice.Slices;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.function.AggregationFunction;
import io.trino.spi.function.AggregationState;
import io.trino.spi.function.CombineFunction;
import io.trino.spi.function.Description;
import io.trino.spi.function.InputFunction;
import io.trino.spi.function.LiteralParameters;
import io.trino.spi.function.OutputFunction;
import io.trino.spi.function.SqlType;
import io.trino.spi.function.TypeParameter;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.Int128;
import io.trino.spi.type.StandardTypes;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarbinaryType;
import java.math.BigInteger;

/**
 * {@code euler_sketch_agg(value [, accuracy_level])}: builds a sketch from a numeric column.
 *
 * <p>The second argument is an accuracy level, a whole number from 1 to 16, never a scaling
 * factor m: level L means m = 2^(L − 1), and level 5 (about 1%) is the default.
 *
 * <p>There is one input method per numeric type, so Trino never casts a value: whole numbers and
 * decimals reach the core's typed adds, which convert them to doubles by the library's own rule
 * (see "Numeric inputs" in docs/SPEC.md). Trino calls none of them for a NULL value.
 *
 * <p>This class is the one-argument form, at the default level. The form that takes a level is
 * {@link EulerSketchAggWithLevelFunction}; Trino wants the two in separate classes because the
 * decimal inputs are generic over precision and scale.
 */
@AggregationFunction("euler_sketch_agg")
@Description("Builds an EulerSketch quantile sketch from a numeric column at accuracy level 5, about 1%")
public final class EulerSketchAggFunction {
  static final String NAME = "euler_sketch_agg";

  private EulerSketchAggFunction() {}

  @InputFunction
  public static void tinyint(
      @AggregationState BuildState state, @SqlType(StandardTypes.TINYINT) long value) {
    addLong(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void smallint(
      @AggregationState BuildState state, @SqlType(StandardTypes.SMALLINT) long value) {
    addLong(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void integer(
      @AggregationState BuildState state, @SqlType(StandardTypes.INTEGER) long value) {
    addLong(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void bigint(
      @AggregationState BuildState state, @SqlType(StandardTypes.BIGINT) long value) {
    addLong(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  public static void real(
      @AggregationState BuildState state, @SqlType(StandardTypes.REAL) long value) {
    addDouble(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, realOf(value));
  }

  @InputFunction
  public static void doublePrecision(
      @AggregationState BuildState state, @SqlType(StandardTypes.DOUBLE) double value) {
    addDouble(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void shortDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState BuildState state,
      @SqlType("decimal(p,s)") long value) {
    addDecimal(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, BigInteger.valueOf(value), type);
  }

  @InputFunction
  @LiteralParameters({"p", "s"})
  public static void longDecimal(
      @TypeParameter("decimal(p,s)") Type type,
      @AggregationState BuildState state,
      @SqlType("decimal(p,s)") Int128 value) {
    addDecimal(NAME, state, LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, value.toBigInteger(), type);
  }

  // ------------------------------------------------------------------ combine and output

  @CombineFunction
  public static void combine(
      @AggregationState BuildState state, @AggregationState BuildState other) {
    combine(NAME, state, other);
  }

  static void combine(
      String name, SketchStates.Slot<LadderEulerSketch> state, SketchStates.Slot<LadderEulerSketch> other) {
    LadderEulerSketch from = other.get();
    if (from == null) {
      return;
    }
    LadderEulerSketch into = state.get();
    if (into == null) {
      state.set(from);
      state.addMemory(SketchStates.sizeOf(from));
      return;
    }
    if (into.scalingFactor() != from.scalingFactor()) {
      throw levelVaries(name, into.accuracyLevel().getAsInt(), from.accuracyLevel().getAsInt());
    }
    long before = SketchStates.sizeOf(into);
    SketchOps.merge(name, into, from);
    state.addMemory(SketchStates.sizeOf(into) - before);
  }

  /** NULL over no rows, or when no value was countable; never an empty sketch. */
  @OutputFunction(StandardTypes.VARBINARY)
  public static void output(@AggregationState BuildState state, BlockBuilder out) {
    LadderEulerSketch sketch = state.get();
    if (sketch == null || sketch.isEmpty()) {
      out.appendNull();
    } else {
      VarbinaryType.VARBINARY.writeSlice(out, Slices.wrappedBuffer(sketch.encode()));
    }
  }

  // ------------------------------------------------------------------ shared steps

  static double realOf(long value) {
    // Trino hands a REAL over as the 32 bits of the float; a float widens to a double exactly.
    return Float.intBitsToFloat((int) value);
  }

  static int levelAt(String name, ValueBlock level, int position) {
    if (level.isNull(position)) {
      throw invalidLevel(name, "got NULL");
    }
    int value = INTEGER.getInt(level, position);
    if (value < LadderEulerSketch.MIN_ACCURACY_LEVEL || value > LadderEulerSketch.MAX_ACCURACY_LEVEL) {
      throw invalidLevel(name, "got " + value);
    }
    return value;
  }

  /** The group's sketch, created at the first value's level; a later level must match it. */
  private static LadderEulerSketch sketch(
      String name, SketchStates.Slot<LadderEulerSketch> state, int level) {
    LadderEulerSketch sketch = state.get();
    if (sketch == null) {
      sketch = LadderEulerSketch.ofAccuracyLevel(level);
      state.set(sketch);
      state.addMemory(SketchStates.sizeOf(sketch));
    } else if (sketch.scalingFactor() != LadderEulerSketch.scalingFactorOfLevel(level)) {
      throw levelVaries(name, sketch.accuracyLevel().getAsInt(), level);
    }
    return sketch;
  }

  static void addLong(
      String name, SketchStates.Slot<LadderEulerSketch> state, int level, long value) {
    LadderEulerSketch sketch = sketch(name, state, level);
    int before = sketch.bucketCount();
    sketch.addLong(value);
    grew(state, sketch, before);
  }

  static void addDouble(
      String name, SketchStates.Slot<LadderEulerSketch> state, int level, double value) {
    LadderEulerSketch sketch = sketch(name, state, level);
    int before = sketch.bucketCount();
    sketch.add(value);
    grew(state, sketch, before);
  }

  static void addDecimal(
      String name, SketchStates.Slot<LadderEulerSketch> state, int level, BigInteger unscaled, Type type) {
    LadderEulerSketch sketch = sketch(name, state, level);
    int before = sketch.bucketCount();
    sketch.addDecimal(unscaled, ((DecimalType) type).getScale());
    grew(state, sketch, before);
  }

  private static void grew(SketchStates.Slot<LadderEulerSketch> state, LadderEulerSketch sketch, int bucketsBefore) {
    if (sketch.bucketCount() != bucketsBefore) {
      state.addMemory(SketchStates.BYTES_PER_BUCKET * (sketch.bucketCount() - bucketsBefore));
    }
  }

  private static RuntimeException invalidLevel(String name, String problem) {
    return SketchOps.error(
        name,
        "invalid_accuracy_level",
        "accuracy_level must be one whole number from 1 to 16, " + problem
            + ". It is an accuracy level, not a scaling factor: level 5 is about 1% and level 16"
            + " about 0.0005%",
        null);
  }

  private static RuntimeException levelVaries(String name, int one, int other) {
    return invalidLevel(name, "the same for every row: got " + one + " and " + other);
  }
}
