package com.dimensionalstrategy.eulersketch.trino;

import static io.trino.spi.type.DoubleType.DOUBLE;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import io.trino.spi.block.ArrayBlockBuilder;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.ArrayType;
import java.util.OptionalDouble;

/**
 * The steps the four one-call percentile classes share. The sketch is built exactly as
 * {@code euler_sketch_agg} builds it, through the same typed adds, and the answer is what
 * {@code euler_sketch_quantile} or {@code euler_sketch_quantiles} returns for that sketch.
 *
 * <p>q is a fraction from 0 to 1 and must be a constant. Like the level it is checked as each
 * row arrives: a q outside 0 to 1 fails the query, and so do two rows of one group that
 * disagree. A NULL q is accepted and gives NULL, as it does in {@code euler_sketch_quantile}.
 */
final class Percentiles {
  static final String ONE = "euler_approx_percentile";
  static final String SEVERAL = "euler_approx_percentiles";

  private static final ArrayType ARRAY_OF_DOUBLE = new ArrayType(DOUBLE);
  private static final double[] NONE = new double[0];

  private Percentiles() {}

  static long sizeOf(Percentile percentile) {
    return 64 + 8L * percentile.quantiles.length + SketchStates.sizeOf(percentile.get());
  }

  /** The group's holder, created when its first value arrives, with this row's q checked. */
  static Percentile one(PercentileState state, ValueBlock q, int position) {
    boolean isNull = q.isNull(position);
    double value = isNull ? 0.0 : DOUBLE.getDouble(q, position);
    Percentile percentile = state.get();
    if (percentile == null) {
      if (!isNull) {
        SketchOps.checkQuantile(ONE, value);
      }
      return create(state, isNull, isNull ? NONE : new double[] {value});
    }
    boolean same = isNull
        ? percentile.nullArgument
        : !percentile.nullArgument
            && Double.doubleToLongBits(percentile.quantiles[0]) == Double.doubleToLongBits(value);
    if (!same) {
      throw varies(ONE, percentile.describe(), isNull ? "NULL" : "[" + value + "]");
    }
    return percentile;
  }

  /** The same for an array of q, where a NULL element is allowed and gives NULL in its place. */
  static Percentile several(PercentileState state, ValueBlock qs, int position) {
    boolean isNull = qs.isNull(position);
    Percentile known = state.get();
    if (known != null && !isNull && !known.nullArgument) {
      // The usual row: the same array as before, compared in place.
      Block elements = ARRAY_OF_DOUBLE.getObject(qs, position);
      boolean same = elements.getPositionCount() == known.quantiles.length;
      for (int i = 0; same && i < known.quantiles.length; i++) {
        double q = known.quantiles[i];
        same = elements.isNull(i)
            ? Double.isNaN(q)
            : Double.doubleToLongBits(DOUBLE.getDouble(elements, i)) == Double.doubleToLongBits(q);
      }
      if (same) {
        return known;
      }
    }
    double[] values = NONE;
    if (!isNull) {
      Block elements = ARRAY_OF_DOUBLE.getObject(qs, position);
      values = new double[elements.getPositionCount()];
      for (int i = 0; i < values.length; i++) {
        values[i] = elements.isNull(i) ? Double.NaN : DOUBLE.getDouble(elements, i);
        if (!elements.isNull(i)) {
          SketchOps.checkQuantile(SEVERAL, values[i]);
        }
      }
    }
    Percentile percentile = state.get();
    if (percentile == null) {
      return create(state, isNull, values);
    }
    if (percentile.nullArgument != isNull || !percentile.sameQuantiles(values)) {
      Percentile row = new Percentile(state);
      row.nullArgument = isNull;
      row.quantiles = values;
      throw varies(SEVERAL, percentile.describe(), row.describe());
    }
    return percentile;
  }

  private static Percentile create(PercentileState state, boolean isNull, double[] quantiles) {
    Percentile percentile = new Percentile(state);
    percentile.nullArgument = isNull;
    percentile.quantiles = quantiles;
    state.set(percentile);
    state.addMemory(64 + 8L * quantiles.length);
    return percentile;
  }

  private static RuntimeException varies(String name, String one, String other) {
    return SketchOps.error(
        name,
        "invalid_quantile",
        "q must be the same for every row: got " + one + " and " + other
            + ". q is a fraction from 0 to 1, not a percentage",
        null);
  }

  static void combine(String name, PercentileState state, PercentileState other) {
    Percentile from = other.get();
    if (from == null) {
      return;
    }
    Percentile into = state.get();
    if (into == null) {
      Percentile moved = create(state, from.nullArgument, from.quantiles);
      moved.set(from.get());
      state.addMemory(SketchStates.sizeOf(from.get()));
      return;
    }
    if (!into.sameQuantiles(from)) {
      throw varies(name, into.describe(), from.describe());
    }
    EulerSketchAggFunction.combine(name, into, from);
  }

  /** The sketch to answer from, or null when the answer is NULL. */
  private static LadderEulerSketch answering(PercentileState state) {
    Percentile percentile = state.get();
    if (percentile == null || percentile.nullArgument || percentile.get() == null
        || percentile.get().isEmpty()) {
      return null;
    }
    return percentile.get();
  }

  static void outputOne(PercentileState state, BlockBuilder out) {
    LadderEulerSketch sketch = answering(state);
    if (sketch == null) {
      out.appendNull();
    } else {
      DOUBLE.writeDouble(out, sketch.quantile(state.get().quantiles[0]).getAsDouble());
    }
  }

  static void outputSeveral(PercentileState state, BlockBuilder out) {
    LadderEulerSketch sketch = answering(state);
    if (sketch == null) {
      out.appendNull();
      return;
    }
    double[] quantiles = state.get().quantiles;
    ((ArrayBlockBuilder) out).buildEntry(elements -> {
      for (double q : quantiles) {
        OptionalDouble value = Double.isNaN(q) ? OptionalDouble.empty() : sketch.quantile(q);
        if (value.isPresent()) {
          DOUBLE.writeDouble(elements, value.getAsDouble());
        } else {
          elements.appendNull();
        }
      }
    });
  }
}
