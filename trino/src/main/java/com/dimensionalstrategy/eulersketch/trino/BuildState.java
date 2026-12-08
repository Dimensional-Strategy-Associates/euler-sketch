package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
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
 * What {@code euler_sketch_agg} holds for one group: the sketch being built, or nothing until
 * the first value arrives. The sketch stays in memory as an object across rows and becomes
 * bytes, in the EulerSketch format itself, only between stages.
 */
@AccumulatorStateMetadata(
    stateSerializerClass = BuildState.Serializer.class,
    stateFactoryClass = BuildState.Factory.class)
public interface BuildState extends AccumulatorState, SketchStates.Slot<LadderEulerSketch> {

  final class Single extends SketchStates.Single<LadderEulerSketch> implements BuildState {}

  final class Grouped extends SketchStates.Grouped<LadderEulerSketch> implements BuildState {}

  final class Factory implements AccumulatorStateFactory<BuildState> {
    @Override
    public BuildState createSingleState() {
      return new Single();
    }

    @Override
    public BuildState createGroupedState() {
      return new Grouped();
    }
  }

  final class Serializer implements AccumulatorStateSerializer<BuildState> {
    @Override
    public Type getSerializedType() {
      return VarbinaryType.VARBINARY;
    }

    @Override
    public void serialize(BuildState state, BlockBuilder out) {
      LadderEulerSketch sketch = state.get();
      if (sketch == null) {
        out.appendNull();
      } else {
        VarbinaryType.VARBINARY.writeSlice(out, Slices.wrappedBuffer(sketch.encode()));
      }
    }

    @Override
    public void deserialize(Block block, int index, BuildState state) {
      if (block.isNull(index)) {
        return;
      }
      LadderEulerSketch sketch =
          LadderEulerSketch.decode(VarbinaryType.VARBINARY.getSlice(block, index).getBytes());
      state.set(sketch);
      state.addMemory(SketchStates.sizeOf(sketch));
    }
  }
}
