package com.dimensionalstrategy.eulersketch.trino;

import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.function.AggregationFunction;
import io.trino.spi.function.AggregationState;
import io.trino.spi.function.CombineFunction;
import io.trino.spi.function.Description;
import io.trino.spi.function.InputFunction;
import io.trino.spi.function.OutputFunction;
import io.trino.spi.function.SqlType;
import io.trino.spi.type.StandardTypes;
import io.trino.spi.type.VarbinaryType;

/**
 * {@code euler_sketch_merge_agg(sketch)}: merges stored sketches, for example daily into monthly.
 *
 * <p>NULL sketches are skipped, and no rows or only NULLs give NULL. Otherwise the result has
 * the coarsest scaling factor that went in, even when every input was empty.
 */
@AggregationFunction("euler_sketch_merge_agg")
@Description("Merges EulerSketch quantile sketches, for example daily sketches into a monthly one")
public final class EulerSketchMergeAggFunction {
  static final String NAME = "euler_sketch_merge_agg";

  private EulerSketchMergeAggFunction() {}

  @InputFunction
  public static void input(
      @AggregationState MergeState state, @SqlType(StandardTypes.VARBINARY) Slice sketch) {
    Merged merged = state.get();
    if (merged == null) {
      merged = new Merged();
      state.set(merged);
    }
    long before = merged.sizeInMemory();
    merged.add(SketchOps.decode(NAME, sketch));
    state.addMemory(merged.sizeInMemory() - before);
  }

  @CombineFunction
  public static void combine(
      @AggregationState MergeState state, @AggregationState MergeState other) {
    Merged from = other.get();
    if (from == null) {
      return;
    }
    Merged into = state.get();
    if (into == null) {
      state.set(from);
      state.addMemory(from.sizeInMemory());
      return;
    }
    long before = into.sizeInMemory();
    into.addAll(from);
    state.addMemory(into.sizeInMemory() - before);
  }

  /** NULL when no sketch went in; otherwise a sketch, even if every input was empty. */
  @OutputFunction(StandardTypes.VARBINARY)
  public static void output(@AggregationState MergeState state, BlockBuilder out) {
    Merged merged = state.get();
    if (merged == null) {
      out.appendNull();
    } else {
      VarbinaryType.VARBINARY.writeSlice(out, Slices.wrappedBuffer(merged.sketch().encode()));
    }
  }
}
