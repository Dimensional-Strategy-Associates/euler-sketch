package com.dimensionalstrategy.eulersketch.trino;

import io.airlift.slice.Slices;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateMetadata;
import io.trino.spi.function.AccumulatorStateSerializer;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarbinaryType;

/**
 * What {@code euler_approx_percentile} and {@code euler_approx_percentiles} hold for one group:
 * a {@link Percentile}, or nothing until the first value arrives.
 */
@AccumulatorStateMetadata(
    stateSerializerClass = PercentileState.Serializer.class,
    stateFactoryClass = PercentileState.Factory.class)
public interface PercentileState extends AccumulatorState, SketchStates.Slot<Percentile> {
  final class Single extends SketchStates.Single<Percentile> implements PercentileState {}

  final class Grouped extends SketchStates.Grouped<Percentile> implements PercentileState {}

  final class Factory implements AccumulatorStateFactory<PercentileState> {
    @Override
    public PercentileState createSingleState() {
      return new Single();
    }

    @Override
    public PercentileState createGroupedState() {
      return new Grouped();
    }
  }

  final class Serializer implements AccumulatorStateSerializer<PercentileState> {
    @Override
    public Type getSerializedType() {
      return VarbinaryType.VARBINARY;
    }

    @Override
    public void serialize(PercentileState state, BlockBuilder out) {
      Percentile percentile = state.get();
      if (percentile == null) {
        out.appendNull();
      } else {
        VarbinaryType.VARBINARY.writeSlice(out, Slices.wrappedBuffer(percentile.toBytes()));
      }
    }

    @Override
    public void deserialize(Block block, int index, PercentileState state) {
      if (block.isNull(index)) {
        return;
      }
      Percentile percentile =
          Percentile.fromBytes(state, VarbinaryType.VARBINARY.getSlice(block, index).getBytes());
      state.set(percentile);
      state.addMemory(Percentiles.sizeOf(percentile));
    }
  }
}
