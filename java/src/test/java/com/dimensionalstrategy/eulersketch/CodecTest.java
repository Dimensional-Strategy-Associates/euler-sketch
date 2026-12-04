package com.dimensionalstrategy.eulersketch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class CodecTest {

  private static String encodeHex(EulerSketch s) {
    return Hex.hex(s.encode());
  }

  private static void assertRejected(String hex, String messagePart) {
    MalformedSketchException e =
        assertThrows(MalformedSketchException.class, () -> EulerSketch.decode(Hex.bytes(hex)));
    assertTrue(
        e.getMessage().contains(messagePart),
        () -> "expected \"" + messagePart + "\" in: " + e.getMessage());
  }

  /** A sketch at m = 16 with the given positive bucket counts set directly. */
  private static EulerSketch withPositive(long[][] buckets) {
    EulerSketch s = new EulerSketch(16);
    for (long[] b : buckets) {
      s.positive.add((int) b[0], b[1]);
      s.total += b[1];
    }
    return s;
  }

  // ------------------------------------------------------------ writer

  @Test
  void blockExampleFromTheSpec() {
    // 16 values 4, 2, 1, 0 … 0 pack to 03 54 00 00 00 00 00.
    Codec.Writer w = new Codec.Writer(7);
    long[] values = {4, 2, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long v : values) {
      w.put(v);
    }
    w.endBlocks();
    assertEquals("03 54 00 00 00 00 00", Hex.hex(w.buf));
  }

  @Test
  void emptySketchIsJustTheHeader() {
    assertEquals("01 00 10", encodeHex(new EulerSketch(16)));
    assertEquals("01 00 7f", encodeHex(new EulerSketch(127)));
    assertEquals("01 00 80 01", encodeHex(new EulerSketch(128)));
    assertEquals("01 00 ff 7f", encodeHex(new EulerSketch(16383)));
    assertEquals("01 00 80 80 02", encodeHex(new EulerSketch(32768)));
    assertEquals(0, EulerSketch.decode(Hex.bytes("01 00 80 80 02")).count());
  }

  @Test
  void zeroCountOnly() {
    EulerSketch s = new EulerSketch(16);
    s.add(0.0, 300);
    assertEquals("01 20 10 ac 02", encodeHex(s));
  }

  @Test
  void tieGoesToDense() {
    // One bucket with count 1: dense is n, first, width 1, one data byte = 4 bytes; sparse is
    // k, first, one width-0 count block = 3 bytes, so sparse wins.
    assertEquals("01 02 10 01 00 00", encodeHex(withPositive(new long[][] {{0, 1}})));
    // Two adjacent buckets, counts 1 and 1: dense 01-width block = 4 bytes; sparse = k, first,
    // gap block (width 0), count block (width 0) = 4 bytes. A tie, so dense.
    assertEquals("01 04 10 02 00 01 03", encodeHex(withPositive(new long[][] {{0, 1}, {1, 1}})));
  }

  @Test
  void negativeIndexesUseZigzag() {
    EulerSketch s = new EulerSketch(16);
    s.negative.add(-3, 2);
    s.total = 2;
    // One bucket of 2 takes 4 bytes either way, so the tie goes to dense (code 2 << 3 = 0x10):
    // n = 1, first = zigzag(-3) = 5, width 2, count 2.
    assertEquals("01 10 10 01 05 02 02", encodeHex(s));
    assertEquals(2, EulerSketch.decode(s.encode()).negative.get(-3));
  }

  @Test
  void denseWithEmptyBlocksInTheMiddle() {
    // Buckets 0 and 40 (count 255 each). Dense: 41 buckets in blocks of 16, 16 and 9.
    EulerSketch s = withPositive(new long[][] {{0, 255}, {40, 255}});
    byte[] bytes = s.encode();
    EulerSketch back = EulerSketch.decode(bytes);
    assertEquals(255, back.positive.get(0));
    assertEquals(255, back.positive.get(40));
    assertArrayEquals(bytes, back.encode());
  }

  @Test
  void largestCountRoundTrips() {
    long max = (1L << 56) - 1;
    EulerSketch s = withPositive(new long[][] {{7, max}});
    s.add(0.0, max);
    EulerSketch back = EulerSketch.decode(s.encode());
    assertEquals(max, back.positive.get(7));
    assertEquals(max, back.zeroCount);
    assertEquals(2 * max, back.count());
  }

  @Test
  void extremeIndexesRoundTrip() {
    for (int m : new int[] {1, 16, 32768}) {
      EulerSketch s = new EulerSketch(m);
      s.positive.add(s.minIndex(), 1);
      s.positive.add(-1, 2);
      s.positive.add(s.maxIndex(), 3);
      s.negative.add(s.minIndex(), 4);
      s.negative.add(s.maxIndex(), 5);
      s.total = 15;
      byte[] bytes = s.encode();
      EulerSketch back = EulerSketch.decode(bytes);
      assertEquals(1, back.positive.get(s.minIndex()));
      assertEquals(3, back.positive.get(s.maxIndex()));
      assertEquals(4, back.negative.get(s.minIndex()));
      assertArrayEquals(bytes, back.encode());
    }
  }

  @Test
  void randomSketchesRoundTripCanonically() {
    Random rnd = new Random(42);
    for (int round = 0; round < 300; round++) {
      int m = 1 << rnd.nextInt(8);
      EulerSketch s = new EulerSketch(m);
      int n = rnd.nextInt(2000);
      double spread = rnd.nextDouble() * 6;
      for (int i = 0; i < n; i++) {
        double v = Math.exp(rnd.nextGaussian() * spread);
        int kind = rnd.nextInt(10);
        s.add(kind == 0 ? -v : kind == 1 ? 0.0 : kind == 2 ? Math.rint(v) : v);
      }
      byte[] bytes = s.encode();
      EulerSketch back = EulerSketch.decode(bytes);
      assertEquals(s.count(), back.count());
      assertArrayEquals(bytes, back.encode());
      if (!s.isEmpty()) {
        assertEquals(s.quantile(0.5), back.quantile(0.5));
      }
    }
  }

  // ------------------------------------------------------------ lenient reads

  @Test
  void acceptsWiderThanNeededBlocks() {
    // Sparse, k = 1, first = 0, count − 1 = 0 written at width 8 instead of 0.
    assertEquals("01 02 10 01 00 00", encodeHex(EulerSketch.decode(Hex.bytes("01 02 10 01 00 08 00"))));
  }

  @Test
  void acceptsLongerVarints() {
    // m = 16 as 90 00, k = 1 as 81 80 00, and a ten-byte varint for first = 0.
    String hex = "01 02 90 00 81 80 00 80 80 80 80 80 80 80 80 80 00 00";
    assertEquals("01 02 10 01 00 00", encodeHex(EulerSketch.decode(Hex.bytes(hex))));
  }

  @Test
  void ignoresSetPaddingBits() {
    // Dense, n = 1, first = 0, width 1, data byte ff: only bit 0 is the count.
    assertEquals("01 02 10 01 00 00", encodeHex(EulerSketch.decode(Hex.bytes("01 04 10 01 00 01 ff"))));
  }

  @Test
  void acceptsDenseStoresWithEmptyEndBuckets() {
    // Dense, n = 3, first = −1 (zigzag 1), width 1, counts 0, 1, 0.
    EulerSketch s = EulerSketch.decode(Hex.bytes("01 04 10 03 01 01 02"));
    assertEquals(1, s.count());
    assertEquals(1, s.positive.get(0));
    assertEquals("01 02 10 01 00 00", encodeHex(s));
  }

  // ------------------------------------------------------------ reject rules

  @Test
  void rejectsBadVersion() {
    assertRejected("00 00 10", "version");
    assertRejected("02 00 10", "version");
  }

  @Test
  void rejectsReservedFlags() {
    assertRejected("01 01 10", "flag bit 0");
    assertRejected("01 40 10", "reserved flag");
    assertRejected("01 80 10", "reserved flag");
    assertRejected("01 06 10 01 00 00", "store code 3");
    assertRejected("01 18 10 01 00 00", "store code 3");
  }

  @Test
  void rejectsScalingFactorOutOfRange() {
    assertRejected("01 00 00", "scaling factor");
    assertRejected("01 00 81 80 02", "scaling factor"); // 32,769
    assertRejected("01 00 ff ff ff ff ff ff ff ff ff 01", "scaling factor"); // 2^64 − 1
  }

  @Test
  void rejectsBadVarints() {
    assertRejected("01 00 80 80 80 80 80 80 80 80 80 80 00", "past 10 bytes");
    assertRejected("01 00 80 80 80 80 80 80 80 80 80 02", "overflows 64 bits");
    assertRejected("01 00 80", "end early");
  }

  @Test
  void rejectsWidthAbove56() {
    assertRejected("01 02 10 01 00 39 00 00 00 00 00 00 00 00", "above 56");
    assertRejected("01 04 10 01 00 ff", "above 56");
    // In the gap sequence of a sparse store as well.
    assertRejected("01 02 10 02 00 39 00 00 00 00 00 00 00 00 00", "above 56");
  }

  @Test
  void rejectsBytesThatEndEarly() {
    assertRejected("", "end early");
    assertRejected("01", "end early");
    assertRejected("01 00", "end early");
    assertRejected("01 20 10", "end early");
    assertRejected("01 02 10", "end early");
    assertRejected("01 02 10 01", "16 times"); // k = 1 with no bytes left: the size check fires first
    assertRejected("01 02 10 01 00", "end early");
    assertRejected("01 04 10 01 00 08", "end early");
    assertRejected("01 02 10 02 00 00", "end early");
    // Every strict prefix of the worked example is rejected.
    byte[] full = Hex.bytes(WorkedExampleTest.CANONICAL);
    for (int len = 0; len < full.length; len++) {
      byte[] prefix = java.util.Arrays.copyOf(full, len);
      assertThrows(MalformedSketchException.class, () -> EulerSketch.decode(prefix));
    }
  }

  @Test
  void rejectsTrailingBytes() {
    assertRejected("01 00 10 00", "continue after");
    assertRejected(WorkedExampleTest.CANONICAL + " 00", "continue after");
  }

  @Test
  void rejectsEmptyPresentParts() {
    assertRejected("01 20 10 00", "zero count is present but 0");
    assertRejected("01 04 10 00 00", "no buckets");
    assertRejected("01 02 10 00 00", "no buckets");
  }

  @Test
  void rejectsDenseStoreOfAllZeros() {
    assertRejected("01 04 10 01 00 00", "all 0");
    assertRejected("01 04 10 11 00 00 00", "all 0"); // 17 buckets, exactly 16 × 3 bytes or fewer
    assertRejected("01 04 10 02 00 03 00", "all 0");
  }

  @Test
  void rejectsCountsOf2To56OrMore() {
    // Zero count 2^56 (varint 80 80 80 80 80 80 80 80 01).
    assertRejected("01 20 10 80 80 80 80 80 80 80 80 01", "zero count is 2^56");
    // Sparse count − 1 = 2^56 − 1, so the count is 2^56.
    assertRejected("01 02 10 01 00 38 ff ff ff ff ff ff ff", "2^56 or more");
  }

  /** Bytes of a sketch at m = 16 with one store: header, then length, zigzag first and a tail. */
  private static byte[] store(int flags, long length, long first, String tailHex) {
    byte[] tail = Hex.bytes(tailHex);
    Codec.Writer w = new Codec.Writer(
        3 + Codec.varintLength(length) + Codec.varintLength(Codec.zigzag(first)) + tail.length);
    w.putByte(1);
    w.putByte(flags);
    w.putByte(16);
    w.putVarint(length);
    w.putVarint(Codec.zigzag(first));
    for (byte b : tail) {
      w.putByte(b);
    }
    return w.buf;
  }

  @Test
  void rejectsIndexesOutsideLoToHi() {
    // At m = 16 the valid range is −35,420 to 35,489.
    final int lo = -35420;
    final int hi = 35489;
    final int sparse = 0x02;
    final int dense = 0x04;
    // The edges themselves are fine, in either store and either layout.
    assertEquals(1, EulerSketch.decode(store(sparse, 1, lo, "00")).count());
    assertEquals(1, EulerSketch.decode(store(sparse, 1, hi, "00")).count());
    assertEquals(1, EulerSketch.decode(store(sparse << 2, 1, lo, "00")).count());
    assertEquals(2, EulerSketch.decode(store(dense, 2, hi - 1, "01 03")).count());
    assertEquals(2, EulerSketch.decode(store(sparse, 2, hi - 1, "00 00")).count());
    assertEquals(2, EulerSketch.decode(store(sparse, 2, lo, "11 fc 14 01 00")).count()); // gap hi − lo − 1 = 70,908 = 0x114fc

    // A store's first index.
    assertRejectedBytes(store(sparse, 1, lo - 1, "00"), "outside the valid range");
    assertRejectedBytes(store(sparse, 1, hi + 1, "00"), "outside the valid range");
    assertRejectedBytes(store(dense << 2, 1, hi + 1, "01 01"), "outside the valid range");
    assertRejectedBytes(store(sparse, 1, Integer.MAX_VALUE, "00"), "outside the valid range");
    assertRejectedBytes(store(sparse, 1, Long.MIN_VALUE, "00"), "outside the valid range");
    assertRejectedBytes(store(sparse, 1, Long.MAX_VALUE, "00"), "outside the valid range");
    // A dense store's last index, first + n − 1.
    assertRejectedBytes(store(dense, 2, hi, "01 03"), "outside the valid range");
    // A sparse index reached by adding gaps: a gap of 0 past hi, one bucket too far from lo,
    // and the largest possible gap, 2^56 − 1.
    assertRejectedBytes(store(sparse, 2, hi, "00 00"), "outside the valid range");
    assertRejectedBytes(store(sparse, 2, lo, "11 fd 14 01 00"), "outside the valid range");
    assertRejectedBytes(store(sparse, 2, 0, "38 ff ff ff ff ff ff ff 00"), "outside the valid range");
  }

  @Test
  void indexRangeDependsOnTheScalingFactor() {
    // Index 3000 is valid at m = 16 but far above hi = 2,218 at m = 1.
    byte[] bytes = store(0x02, 1, 3000, "00");
    assertEquals(1, EulerSketch.decode(bytes).count());
    bytes[2] = 1;
    assertRejectedBytes(bytes, "outside the valid range");
  }

  @Test
  void rejectsStoresLargerThanSixteenTimesTheBytesLeft() {
    // Dense n = 33 with 2 bytes left after it (first and one width byte): 33 > 32.
    assertRejected("01 04 10 21 00 00", "16 times");
    // n = 32 passes that check and then simply ends early.
    assertRejected("01 04 10 20 00 00", "end early");
    // Sparse k = 17 with 1 byte left.
    assertRejected("01 02 10 11 00", "16 times");
    // Absurd bucket counts never reach an allocation or a loop.
    assertRejected("01 04 10 ff ff ff ff ff ff ff ff ff 01 00 00", "16 times");
    assertRejected("01 02 10 ff ff ff ff ff ff ff ff ff 01 00 00", "16 times");
    assertRejected("01 02 10 80 80 80 80 80 80 80 80 80 01 00 00", "16 times");
  }

  @Test
  void rejectsTotalAbove2To63Minus1() {
    // 129 sparse buckets of 2^56 − 1 each total more than 2^63 − 1.
    int k = 129;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.write(Hex.bytes("01 02 10 81 01 00"), 0, 6);
    for (int left = k - 1; left > 0; left -= Math.min(16, left)) {
      out.write(0); // gaps, width 0
    }
    for (int left = k; left > 0; left -= Math.min(16, left)) {
      int len = Math.min(16, left);
      out.write(56);
      byte[] data = new byte[len * 7];
      java.util.Arrays.fill(data, (byte) 0xff);
      data[0] = (byte) 0xfe; // first value of each block is 2^56 − 2, the rest 2^56 − 1
      out.write(data, 0, data.length);
    }
    MalformedSketchException e =
        assertThrows(MalformedSketchException.class, () -> EulerSketch.decode(out.toByteArray()));
    // Either rule may fire first; with these values only the total rule can.
    assertTrue(e.getMessage().contains("2^56") || e.getMessage().contains("total"), e.getMessage());
  }

  @Test
  void totalOfExactly2To63Minus1IsAccepted() {
    // 128 buckets of 2^56 − 1 are 2^63 − 128; a zero count of 127 brings the total to 2^63 − 1.
    EulerSketch s = new EulerSketch(16);
    for (int i = 0; i < 128; i++) {
      s.positive.add(i, (1L << 56) - 1);
    }
    s.total = Long.MAX_VALUE - 127;
    s.add(0.0, 127);
    assertEquals(Long.MAX_VALUE, s.count());
    byte[] bytes = s.encode();
    assertEquals(Long.MAX_VALUE, EulerSketch.decode(bytes).count());
    // One more zero pushes the total over.
    bytes[1] |= 0x20;
    byte[] over = bytes.clone();
    over[3] = (byte) 0x80; // zero count 127 -> 128 as a two-byte varint needs a longer array
    byte[] longer = new byte[over.length + 1];
    System.arraycopy(over, 0, longer, 0, 4);
    longer[4] = 0x01;
    System.arraycopy(over, 4, longer, 5, over.length - 4);
    assertRejectedBytes(longer, "total");
  }

  private static void assertRejectedBytes(byte[] bytes, String messagePart) {
    MalformedSketchException e =
        assertThrows(MalformedSketchException.class, () -> EulerSketch.decode(bytes));
    assertTrue(e.getMessage().contains(messagePart), e.getMessage());
  }

  @Test
  void randomBytesNeverCrashTheDecoder() {
    Random rnd = new Random(7);
    byte[] seed = Hex.bytes(WorkedExampleTest.CANONICAL);
    for (int round = 0; round < 200_000; round++) {
      byte[] bytes = seed.clone();
      int flips = 1 + rnd.nextInt(3);
      for (int f = 0; f < flips; f++) {
        bytes[rnd.nextInt(bytes.length)] = (byte) rnd.nextInt(256);
      }
      try {
        EulerSketch s = EulerSketch.decode(bytes);
        // Whatever decodes must re-encode to canonical bytes that decode to the same thing.
        byte[] canonical = s.encode();
        assertArrayEquals(canonical, EulerSketch.decode(canonical).encode());
      } catch (MalformedSketchException expected) {
        // fine
      }
    }
  }
}
