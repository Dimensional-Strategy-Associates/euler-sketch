package com.dimensionalstrategy.eulersketch;

import com.dimensionalstrategy.eulersketch.MalformedSketchException.Reason;
import java.util.Objects;
import java.util.function.IntFunction;

/** The EulerSketch v1 byte format: canonical encoding and lenient, strictly checked decoding. */
final class Codec {
  static final int VERSION = 1;
  static final int BLOCK_SIZE = 16;
  static final int MAX_WIDTH = 56;

  private static final int FLAG_DOUBLE_COUNTS = 0x01;
  private static final int FLAG_ZERO_COUNT = 0x20;
  private static final int FLAGS_RESERVED = 0xC0;
  private static final int CODE_NONE = 0;
  private static final int CODE_SPARSE = 1;
  private static final int CODE_DENSE = 2;

  private Codec() {}

  // ---------------------------------------------------------------- primitives

  /** Bytes in the shortest varint of an unsigned 64-bit value. */
  static int varintLength(long value) {
    int bits = 64 - Long.numberOfLeadingZeros(value | 1);
    return (bits + 6) / 7;
  }

  static long zigzag(long n) {
    return (n << 1) ^ (n >> 63);
  }

  static long unzigzag(long z) {
    return (z >>> 1) ^ -(z & 1);
  }

  /** Bit length of the largest value in a block, given the OR of all its values. */
  static int width(long orOfValues) {
    return 64 - Long.numberOfLeadingZeros(orOfValues);
  }

  /** Bytes taken by one block: the width byte plus ceil(length × width / 8) data bytes. */
  static long blockBytes(long length, int width) {
    return 1 + (length * width + 7) / 8;
  }

  // ---------------------------------------------------------------- encoding

  /** One store's sorted buckets and the size of each layout, computed in a single pass. */
  private static final class Plan {
    final int[] keys;
    final long[] counts;
    final long denseSize;
    final long sparseSize;

    Plan(Store store) {
      keys = store.sortedKeys();
      int k = keys.length;
      counts = new long[k];
      if (k == 0) {
        denseSize = 0;
        sparseSize = 0;
        return;
      }
      long first = keys[0];
      long n = keys[k - 1] - first + 1;
      int firstLength = varintLength(zigzag(first));
      long dense = varintLength(n) + firstLength;
      long sparse = varintLength(k) + firstLength;

      long denseBlock = 0; // which block of 16 dense positions is open
      long denseOr = 0;
      int gapLength = 0;
      long gapOr = 0;
      int countLength = 0;
      long countOr = 0;

      for (int j = 0; j < k; j++) {
        long count = store.get(keys[j]);
        if (count > EulerSketch.MAX_BUCKET_COUNT) {
          throw new ArithmeticException("bucket count has reached 2^56");
        }
        counts[j] = count;

        long block = (keys[j] - first) >>> 4;
        if (block != denseBlock) {
          // Close the open block; every wholly empty block in between is a lone width byte.
          dense += blockBytes(BLOCK_SIZE, width(denseOr)) + (block - denseBlock - 1);
          denseBlock = block;
          denseOr = 0;
        }
        denseOr |= count;

        if (j > 0) {
          gapOr |= (long) keys[j] - keys[j - 1] - 1;
          if (++gapLength == BLOCK_SIZE) {
            sparse += blockBytes(BLOCK_SIZE, width(gapOr));
            gapLength = 0;
            gapOr = 0;
          }
        }
        countOr |= count - 1;
        if (++countLength == BLOCK_SIZE) {
          sparse += blockBytes(BLOCK_SIZE, width(countOr));
          countLength = 0;
          countOr = 0;
        }
      }
      dense += blockBytes(n - BLOCK_SIZE * denseBlock, width(denseOr));
      if (gapLength > 0) {
        sparse += blockBytes(gapLength, width(gapOr));
      }
      if (countLength > 0) {
        sparse += blockBytes(countLength, width(countOr));
      }
      denseSize = dense;
      sparseSize = sparse;
    }

    /** Sparse only when strictly smaller; a tie goes to dense. */
    int code() {
      if (keys.length == 0) {
        return CODE_NONE;
      }
      return sparseSize < denseSize ? CODE_SPARSE : CODE_DENSE;
    }

    long size() {
      return Math.min(denseSize, sparseSize);
    }
  }

  static byte[] encode(EulerSketch sketch) {
    if (sketch.zeroCount > EulerSketch.MAX_BUCKET_COUNT) {
      throw new ArithmeticException("zero count has reached 2^56");
    }
    Plan pos = new Plan(sketch.positive);
    Plan neg = new Plan(sketch.negative);
    int m = sketch.scalingFactor();

    long size = 2 + varintLength(m) + pos.size() + neg.size();
    int flags = (pos.code() << 1) | (neg.code() << 3);
    if (sketch.zeroCount > 0) {
      flags |= FLAG_ZERO_COUNT;
      size += varintLength(sketch.zeroCount);
    }
    if (size > Integer.MAX_VALUE - 8) {
      throw new IllegalStateException("encoded sketch would exceed the largest byte array");
    }

    Writer out = new Writer((int) size);
    out.putByte(VERSION);
    out.putByte(flags);
    out.putVarint(m);
    if (sketch.zeroCount > 0) {
      out.putVarint(sketch.zeroCount);
    }
    writeStore(out, pos);
    writeStore(out, neg);
    if (out.pos != out.buf.length) {
      throw new IllegalStateException("sized " + out.buf.length + " bytes but wrote " + out.pos);
    }
    return out.buf;
  }

  private static void writeStore(Writer out, Plan plan) {
    int[] keys = plan.keys;
    long[] counts = plan.counts;
    int k = keys.length;
    switch (plan.code()) {
      case CODE_DENSE: {
        out.putVarint((long) keys[k - 1] - keys[0] + 1);
        out.putVarint(zigzag(keys[0]));
        out.put(counts[0]);
        for (int j = 1; j < k; j++) {
          for (long empty = (long) keys[j] - keys[j - 1] - 1; empty > 0; empty--) {
            out.put(0);
          }
          out.put(counts[j]);
        }
        out.endBlocks();
        break;
      }
      case CODE_SPARSE: {
        out.putVarint(k);
        out.putVarint(zigzag(keys[0]));
        for (int j = 1; j < k; j++) {
          out.put((long) keys[j] - keys[j - 1] - 1);
        }
        out.endBlocks();
        for (int j = 0; j < k; j++) {
          out.put(counts[j] - 1);
        }
        out.endBlocks();
        break;
      }
      default:
        break;
    }
  }

  /** Writes bytes, varints and bit-packed blocks into an exactly sized array. */
  static final class Writer {
    final byte[] buf;
    int pos;
    private final long[] block = new long[BLOCK_SIZE];
    private int blockLength;

    Writer(int size) {
      buf = new byte[size];
    }

    void putByte(int b) {
      buf[pos++] = (byte) b;
    }

    void putVarint(long value) {
      while ((value & ~0x7FL) != 0) {
        buf[pos++] = (byte) (value | 0x80);
        value >>>= 7;
      }
      buf[pos++] = (byte) value;
    }

    /** Appends a value to the open block, writing the block out when it reaches 16 values. */
    void put(long value) {
      block[blockLength++] = value;
      if (blockLength == BLOCK_SIZE) {
        endBlocks();
      }
    }

    /** Writes the open block, if it holds anything, so the next sequence starts a fresh one. */
    void endBlocks() {
      if (blockLength == 0) {
        return;
      }
      long or = 0;
      for (int j = 0; j < blockLength; j++) {
        or |= block[j];
      }
      int w = width(or);
      if (w > MAX_WIDTH) {
        throw new ArithmeticException("value of 2^56 or more cannot be written");
      }
      buf[pos++] = (byte) w;
      // At most 7 bits wait in acc between values, so acc never needs more than 63 bits.
      long acc = 0;
      int bits = 0;
      for (int j = 0; j < blockLength; j++) {
        acc |= block[j] << bits;
        bits += w;
        while (bits >= 8) {
          buf[pos++] = (byte) acc;
          acc >>>= 8;
          bits -= 8;
        }
      }
      if (bits > 0) {
        buf[pos++] = (byte) acc;
      }
      blockLength = 0;
    }
  }

  // ---------------------------------------------------------------- decoding

  static <T extends EulerSketch> T decode(byte[] bytes, IntFunction<T> factory) {
    Objects.requireNonNull(bytes, "bytes");
    Reader in = new Reader(bytes);
    int version = in.readByte();
    if (version != VERSION) {
      throw new MalformedSketchException(Reason.VERSION, "unsupported version " + version);
    }
    int flags = in.readByte();
    if ((flags & FLAG_DOUBLE_COUNTS) != 0) {
      throw new MalformedSketchException(Reason.RESERVED_FLAG, "flag bit 0 (double counts) is not supported in v1");
    }
    if ((flags & FLAGS_RESERVED) != 0) {
      throw new MalformedSketchException(Reason.RESERVED_FLAG, "reserved flag bit 6 or 7 is set");
    }
    int posCode = (flags >> 1) & 3;
    int negCode = (flags >> 3) & 3;
    if (posCode == 3 || negCode == 3) {
      throw new MalformedSketchException(Reason.STORE_CODE, "store code 3 is reserved");
    }
    long m = in.readVarint();
    if (m == 0 || Long.compareUnsigned(m, EulerSketch.MAX_SCALING_FACTOR) > 0) {
      throw new MalformedSketchException(Reason.FACTOR_RANGE,
          "scaling factor must be from 1 to 32768, got " + Long.toUnsignedString(m));
    }

    T sketch = factory.apply((int) m);
    if ((flags & FLAG_ZERO_COUNT) != 0) {
      long zero = in.readVarint();
      if (zero == 0) {
        throw new MalformedSketchException(Reason.EMPTY_PART, "zero count is present but 0");
      }
      if (Long.compareUnsigned(zero, EulerSketch.MAX_BUCKET_COUNT) > 0) {
        throw new MalformedSketchException(Reason.COUNT_LIMIT, "zero count is 2^56 or more");
      }
      sketch.zeroCount = zero;
      sketch.total = zero;
    }
    readStore(in, posCode, sketch, sketch.positive);
    readStore(in, negCode, sketch, sketch.negative);
    if (in.pos != bytes.length) {
      throw new MalformedSketchException(Reason.TRAILING_BYTES,
          (bytes.length - in.pos) + " bytes continue after the last part");
    }
    return sketch;
  }

  private static void readStore(Reader in, int code, EulerSketch sketch, Store store) {
    if (code == CODE_NONE) {
      return;
    }
    long length = in.readVarint(); // n for dense, k for sparse
    if (length == 0) {
      throw new MalformedSketchException(Reason.EMPTY_PART, "a present store has no buckets");
    }
    // Every block of 16 values takes at least its width byte, so a larger store can never be
    // complete. Checked before anything is sized or looped by `length`.
    if (Long.compareUnsigned(length, 16L * (in.buf.length - in.pos)) > 0) {
      throw new MalformedSketchException(Reason.TRUNCATED,
          "a store claims more than 16 times as many buckets as bytes are left");
    }
    long lo = sketch.minIndex();
    long hi = sketch.maxIndex();
    long first = unzigzag(in.readVarint());
    if (first < lo || first > hi) {
      throw indexOutOfRange(first, lo, hi);
    }

    if (code == CODE_DENSE) {
      if (length - 1 > hi - first) {
        throw indexOutOfRange(first + length - 1, lo, hi);
      }
      BlockReader counts = new BlockReader(in.buf, in.pos, length);
      boolean any = false;
      for (long j = 0; j < length; j++) {
        long count = counts.next();
        if (count != 0) {
          any = true;
          addBucket(sketch, store, first + j, count);
        }
      }
      if (!any) {
        throw new MalformedSketchException(Reason.DENSE_ALL_ZERO, "a dense store's counts are all 0");
      }
      in.pos = counts.pos;
    } else {
      // The gaps are all packed before the counts. Find where the counts start, then read the
      // two sequences side by side so nothing has to be buffered.
      int countsStart = BlockReader.skip(in.buf, in.pos, length - 1);
      BlockReader gaps = new BlockReader(in.buf, in.pos, length - 1);
      BlockReader counts = new BlockReader(in.buf, countsStart, length);
      long index = first;
      for (long j = 0; j < length; j++) {
        if (j > 0) {
          index += gaps.next() + 1; // a gap is below 2^56, so this cannot overflow a long
          if (index > hi) {
            throw indexOutOfRange(index, lo, hi);
          }
        }
        long count = counts.next() + 1;
        if (count > EulerSketch.MAX_BUCKET_COUNT) {
          throw new MalformedSketchException(Reason.COUNT_LIMIT, "bucket count is 2^56 or more");
        }
        addBucket(sketch, store, index, count);
      }
      in.pos = counts.pos;
    }
  }

  private static void addBucket(EulerSketch sketch, Store store, long index, long count) {
    if (count > Long.MAX_VALUE - sketch.total) {
      throw new MalformedSketchException(Reason.TOTAL_OVERFLOW, "total count exceeds 2^63 - 1");
    }
    store.add((int) index, count);
    sketch.total += count;
  }

  private static MalformedSketchException indexOutOfRange(long index, long lo, long hi) {
    return new MalformedSketchException(Reason.INDEX_RANGE,
        "bucket index " + index + " is outside the valid range " + lo + " to " + hi);
  }

  private static MalformedSketchException endsEarly() {
    return new MalformedSketchException(Reason.TRUNCATED, "the bytes end early");
  }

  private static final class Reader {
    final byte[] buf;
    int pos;

    Reader(byte[] buf) {
      this.buf = buf;
    }

    int readByte() {
      if (pos >= buf.length) {
        throw endsEarly();
      }
      return buf[pos++] & 0xFF;
    }

    /** Reads an unsigned LEB128 varint of at most 10 bytes; longer-than-needed forms are fine. */
    long readVarint() {
      long result = 0;
      for (int j = 0; j < 10; j++) {
        int b = readByte();
        if (j == 9 && (b & 0x7F) > 1) {
          throw new MalformedSketchException(Reason.VARINT, "a varint overflows 64 bits");
        }
        result |= (long) (b & 0x7F) << (7 * j);
        if ((b & 0x80) == 0) {
          return result;
        }
      }
      throw new MalformedSketchException(Reason.VARINT, "a varint runs past 10 bytes");
    }
  }

  /** Reads a sequence of values bit-packed in blocks of 16. */
  static final class BlockReader {
    private final byte[] buf;
    int pos;
    private long remaining; // values left in the whole sequence
    private int inBlock; // values left in the open block
    private int blockEnd;
    private int w;
    private long acc;
    private int bits;

    BlockReader(byte[] buf, int pos, long count) {
      this.buf = buf;
      this.pos = pos;
      this.remaining = count;
    }

    /** Reads a block's width byte at {@code pos} and returns the position just past its data. */
    private static int blockEnd(byte[] buf, int pos, int length) {
      if (pos >= buf.length) {
        throw endsEarly();
      }
      int w = buf[pos] & 0xFF;
      if (w > MAX_WIDTH) {
        throw new MalformedSketchException(Reason.WIDTH, "block width " + w + " is above 56");
      }
      int dataBytes = (length * w + 7) / 8;
      if (dataBytes > buf.length - pos - 1) {
        throw endsEarly();
      }
      return pos + 1 + dataBytes;
    }

    /** The position just past a sequence of {@code count} values, checking each block header. */
    static int skip(byte[] buf, int pos, long count) {
      while (count > 0) {
        int length = (int) Math.min(BLOCK_SIZE, count);
        pos = blockEnd(buf, pos, length);
        count -= length;
      }
      return pos;
    }

    long next() {
      if (inBlock == 0) {
        inBlock = (int) Math.min(BLOCK_SIZE, remaining);
        blockEnd = blockEnd(buf, pos, inBlock);
        w = buf[pos++] & 0xFF;
        acc = 0;
        bits = 0;
      }
      // bits < w <= 56 on entry to the loop body, so the shift stays below 56.
      while (bits < w) {
        acc |= (long) (buf[pos++] & 0xFF) << bits;
        bits += 8;
      }
      long value = acc & ((1L << w) - 1);
      acc >>>= w;
      bits -= w;
      remaining--;
      if (--inBlock == 0) {
        pos = blockEnd; // any bits left in acc are padding, which readers ignore
      }
      return value;
    }
  }
}
