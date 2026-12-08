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
 * What {@code euler_sketch_merge_agg} holds for one group: a {@link Merged}, or nothing until
 * the first non-NULL sketch arrives.
 */
@AccumulatorStateMetadata(
    stateSerializerClass = MergeState.Serializer.class,
    stateFactoryClass = MergeState.Factory.class)
public interface MergeState extends AccumulatorState, SketchStates.Slot<Merged> {

  final class Single extends SketchStates.Single<Merged> implements MergeState {}

  final class Grouped extends SketchStates.Grouped<Merged> implements MergeState {}

  final class Factory implements AccumulatorStateFactory<MergeState> {
    @Override
    public MergeState createSingleState() {
      return new Single();
    }

    @Override
    public MergeState createGroupedState() {
      return new Grouped();
    }
  }

  final class Serializer implements AccumulatorStateSerializer<MergeState> {
    @Override
    public Type getSerializedType() {
      return VarbinaryType.VARBINARY;
    }

    @Override
    public void serialize(MergeState state, BlockBuilder out) {
      Merged merged = state.get();
      if (merged == null) {
        out.appendNull();
      } else {
        VarbinaryType.VARBINARY.writeSlice(out, Slices.wrappedBuffer(merged.toBytes()));
      }
    }

    @Override
    public void deserialize(Block block, int index, MergeState state) {
      if (block.isNull(index)) {
        return;
      }
      Merged merged = Merged.fromBytes(VarbinaryType.VARBINARY.getSlice(block, index).getBytes());
      state.set(merged);
      state.addMemory(merged.sizeInMemory());
    }
  }
}
