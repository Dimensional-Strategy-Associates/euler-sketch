package com.dimensionalstrategy.eulersketch;

import java.util.Arrays;

/**
 * In-memory bucket counts for one sign: an open-addressing hash map from bucket index to count.
 *
 * <p>Memory grows with the number of non-empty buckets, not with the index span, so decoding a
 * sketch whose two buckets sit at opposite ends of the 32-bit index range stays cheap. A count
 * of 0 marks a free slot, since every stored bucket holds at least 1.
 */
final class Store {
  private int[] keys;
  private long[] counts;
  private int shift;
  private int size;
  /** Keys in ascending order, or null when a new key has arrived since the last sort. */
  private int[] sorted;

  Store() {
    this(4);
  }

  private Store(int log2Capacity) {
    keys = new int[1 << log2Capacity];
    counts = new long[1 << log2Capacity];
    shift = 32 - log2Capacity;
  }

  boolean isEmpty() {
    return size == 0;
  }

  int size() {
    return size;
  }

  private int slot(int key) {
    int mask = keys.length - 1;
    int i = (key * 0x9E3779B9) >>> shift;
    while (counts[i] != 0 && keys[i] != key) {
      i = (i + 1) & mask;
    }
    return i;
  }

  long get(int key) {
    return counts[slot(key)];
  }

  /**
   * Adds {@code delta} (at least 1) to a bucket. Throws, leaving the store unchanged, if the
   * bucket would reach 2^56.
   */
  void add(int key, long delta) {
    int i = slot(key);
    long current = counts[i];
    if (delta > EulerSketch.MAX_BUCKET_COUNT - current) {
      throw new ArithmeticException("bucket count would reach 2^56");
    }
    counts[i] = current + delta;
    if (current == 0) {
      keys[i] = key;
      size++;
      sorted = null;
      if (size * 2 > keys.length) {
        grow();
      }
    }
  }

  private void grow() {
    int[] oldKeys = keys;
    long[] oldCounts = counts;
    keys = new int[oldKeys.length * 2];
    counts = new long[oldKeys.length * 2];
    shift--;
    for (int j = 0; j < oldKeys.length; j++) {
      if (oldCounts[j] != 0) {
        int i = slot(oldKeys[j]);
        keys[i] = oldKeys[j];
        counts[i] = oldCounts[j];
      }
    }
  }

  /** Non-empty bucket indexes in ascending order. The array is shared: callers must not modify it. */
  int[] sortedKeys() {
    if (sorted == null) {
      int[] out = new int[size];
      int n = 0;
      for (int j = 0; j < keys.length; j++) {
        if (counts[j] != 0) {
          out[n++] = keys[j];
        }
      }
      Arrays.sort(out);
      sorted = out;
    }
    return sorted;
  }

  /** Throws if adding every bucket of {@code other} would push any bucket to 2^56. */
  void checkAddAll(Store other) {
    for (int j = 0; j < other.keys.length; j++) {
      long c = other.counts[j];
      if (c != 0 && c > EulerSketch.MAX_BUCKET_COUNT - get(other.keys[j])) {
        throw new ArithmeticException("bucket count would reach 2^56");
      }
    }
  }

  /** Adds every bucket of {@code other}. Call {@link #checkAddAll} first to keep this atomic. */
  void addAll(Store other) {
    // Snapshot the arrays: when other == this no key is new, so nothing is rehashed mid-loop.
    int[] otherKeys = other.keys;
    long[] otherCounts = other.counts;
    for (int j = 0; j < otherKeys.length; j++) {
      long c = otherCounts[j];
      if (c != 0) {
        add(otherKeys[j], c);
      }
    }
  }

  /** A new store with every bucket j moved to floor(j / k), rounding toward minus infinity. */
  Store folded(int k) {
    Store out = new Store();
    for (int j = 0; j < keys.length; j++) {
      if (counts[j] != 0) {
        out.add(Math.floorDiv(keys[j], k), counts[j]);
      }
    }
    return out;
  }

  Store copy() {
    Store out = new Store(32 - shift);
    System.arraycopy(keys, 0, out.keys, 0, keys.length);
    System.arraycopy(counts, 0, out.counts, 0, counts.length);
    out.size = size;
    return out;
  }
}
