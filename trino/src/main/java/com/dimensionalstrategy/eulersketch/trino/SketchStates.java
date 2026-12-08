package com.dimensionalstrategy.eulersketch.trino;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import io.trino.spi.function.GroupedAccumulatorState;
import java.util.Arrays;

/**
 * The storage both aggregates' states share: one object for a query with no GROUP BY, and one
 * per group otherwise, with an estimate of the memory they hold for Trino's accounting.
 */
final class SketchStates {
  private SketchStates() {}

  /** Two bucket maps of 16 slots, the sketch's own fields and the object headers. */
  private static final long EMPTY_SKETCH_BYTES = 560;
  /** A bucket's key and count, in a map kept at most half full. */
  static final long BYTES_PER_BUCKET = 32;

  /** A rough size in memory for a sketch, growing with its non-empty buckets. */
  static long sizeOf(EulerSketch sketch) {
    return sketch == null ? 0 : EMPTY_SKETCH_BYTES + BYTES_PER_BUCKET * sketch.bucketCount();
  }

  /** One slot holding a value of type T. */
  interface Slot<T> {
    T get();

    void set(T value);

    /** Tells the slot that its value's size changed by {@code delta} bytes. */
    void addMemory(long delta);
  }

  static class Single<T> implements Slot<T> {
    private T value;
    private long memory;

    @Override
    public T get() {
      return value;
    }

    @Override
    public void set(T value) {
      this.value = value;
    }

    @Override
    public void addMemory(long delta) {
      memory += delta;
    }

    public long getEstimatedSize() {
      return 32 + memory;
    }
  }

  /** One value per group. Trino sets the group before each call and grows the capacity. */
  static class Grouped<T> implements Slot<T>, GroupedAccumulatorState {
    private Object[] values = new Object[16];
    private int groupId;
    private long memory;

    @Override
    public void setGroupId(int groupId) {
      this.groupId = groupId;
    }

    @Override
    public void ensureCapacity(int size) {
      if (size > values.length) {
        values = Arrays.copyOf(values, Math.max(size, values.length + (values.length >> 1)));
      }
    }

    @Override
    @SuppressWarnings("unchecked")
    public T get() {
      return (T) values[groupId];
    }

    @Override
    public void set(T value) {
      values[groupId] = value;
    }

    @Override
    public void addMemory(long delta) {
      memory += delta;
    }

    @Override
    public long getEstimatedSize() {
      return 48 + 8L * values.length + memory;
    }
  }
}
