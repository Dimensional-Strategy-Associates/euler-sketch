package com.dimensionalstrategy.eulersketch.conformance;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The checked-in inputs of the conformance suite. {@link #files()} turns them into the case
 * files under {@code conformance/v1/}, with every expectation computed by the Java reference
 * through {@link ConformanceRunner#evaluate}, never typed by hand.
 *
 * <p>Cases are only ever added. Ids are stable: never rename or reuse one.
 */
final class ConformanceCases {
  static final long MAX_COUNT = (1L << 56) - 1;
  private static final int[] LADDER = {
    1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768
  };

  private final Map<String, List<Map<String, Object>>> files = new LinkedHashMap<>();

  private ConformanceCases() {}

  /** File name to file content, for every file of the suite. */
  static Map<String, String> files() {
    ConformanceCases c = new ConformanceCases();
    c.buildCases();
    c.acceptCases();
    c.rejectCases();
    c.queryCases();
    c.mergeCases();
    c.accuracyCases();
    c.levelCases();
    c.convertCases();
    c.textCases();
    c.mathCases();
    c.boundsCases();
    c.sumCases();
    c.subtractCases();
    c.testCases();
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, List<Map<String, Object>>> e : c.files.entrySet()) {
      Map<String, Object> envelope = new LinkedHashMap<>();
      envelope.put("suite", ConformanceRunner.SUITE);
      envelope.put("format", ConformanceRunner.FORMAT);
      envelope.put("sketch_version", ConformanceRunner.SKETCH_VERSION);
      envelope.put("cases", e.getValue());
      out.put(e.getKey() + ".json", Json.write(envelope));
    }
    return out;
  }

  // ------------------------------------------------------------------ helpers

  static String d(double v) {
    return ConformanceRunner.formatDouble(v);
  }

  static Map<String, Object> rep(double v, long times) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("value", d(v));
    out.put("times", Long.toString(times));
    return out;
  }

  /** Values as the suite spells them: a Double becomes a hex float, a repeat object stays. */
  private static List<Object> values(Object... vs) {
    List<Object> out = new ArrayList<>();
    for (Object v : vs) {
      out.add(v instanceof Double ? d((Double) v) : v);
    }
    return out;
  }

  /**
   * Adds a case. {@code error} is the error code the case must produce, or null when it must
   * succeed; a case that does not behave as its author intended fails generation.
   */
  private Map<String, Object> add(
      String file, String name, String op, String note, String error, Object... inputs) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("id", file + "/" + name);
    c.put("op", op);
    c.put("note", note);
    for (int i = 0; i < inputs.length; i += 2) {
      c.put((String) inputs[i], inputs[i + 1]);
    }
    Map<String, Object> expect = ConformanceRunner.evaluate(c);
    Object actualError = expect.get("error");
    if (error == null ? actualError != null : !error.equals(actualError)) {
      throw new AssertionError(c.get("id") + ": wanted error " + error + ", got " + expect);
    }
    c.put("expect", expect);
    List<Map<String, Object>> list = files.computeIfAbsent(file, k -> new ArrayList<>());
    for (Map<String, Object> other : list) {
      if (other.get("id").equals(c.get("id"))) {
        throw new AssertionError("duplicate id " + c.get("id"));
      }
    }
    list.add(c);
    return c;
  }

  @SuppressWarnings("unchecked")
  private static String sketchOf(Map<String, Object> buildCase) {
    return (String) ((Map<String, Object>) buildCase.get("expect")).get("sketch");
  }

  private Map<String, Object> build(String name, String note, int m, Object... vs) {
    return add("build", name, "build", note, null, "m", Integer.toString(m), "values", values(vs));
  }

  /** The canonical bytes of a sketch built from values, for use as another case's input. */
  static String sk(int m, Object... vs) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("id", "(input)");
    c.put("op", "build");
    c.put("m", Integer.toString(m));
    c.put("values", values(vs));
    return (String) ConformanceRunner.evaluate(c).get("sketch");
  }

  /** Hand-assembled sketch bytes, for inputs no conforming writer produces. */
  static final class Bytes {
    private final StringBuilder hex = new StringBuilder();

    Bytes raw(int... bytes) {
      for (int b : bytes) {
        if (hex.length() > 0) {
          hex.append(' ');
        }
        hex.append(String.format("%02x", b & 0xFF));
      }
      return this;
    }

    Bytes varint(long v) {
      while ((v & ~0x7FL) != 0) {
        raw((int) (v & 0x7F) | 0x80);
        v >>>= 7;
      }
      return raw((int) v);
    }

    Bytes zigzag(long n) {
      return varint((n << 1) ^ (n >> 63));
    }

    Bytes repeat(int count, int... bytes) {
      for (int i = 0; i < count; i++) {
        raw(bytes);
      }
      return this;
    }

    @Override
    public String toString() {
      return hex.toString();
    }
  }

  static Bytes header(int flags, int m) {
    return new Bytes().raw(1, flags).varint(m);
  }

  private static double scale(int m) {
    return m * 3.125;
  }

  /** The spec's index formula, used only to pick interesting inputs. */
  private static long index(int m, double v) {
    return (long) Math.floor(StrictMath.log(v) * scale(m));
  }

  private static double gamma(int m) {
    return StrictMath.exp(1.0 / scale(m));
  }

  private static double zeroThreshold(int m) {
    return gamma(m) * Double.MIN_NORMAL;
  }

  /** A double v with index(v) >= k whose lower neighbour has index below k. */
  static double flip(int m, int k) {
    double x = StrictMath.exp(k / scale(m));
    long lo = Double.doubleToLongBits(x * (1 - 1e-9));
    long hi = Double.doubleToLongBits(x * (1 + 1e-9));
    if (index(m, Double.longBitsToDouble(lo)) >= k || index(m, Double.longBitsToDouble(hi)) < k) {
      throw new AssertionError("no bracket for m=" + m + " k=" + k);
    }
    while (hi - lo > 1) {
      long mid = lo + (hi - lo) / 2;
      if (index(m, Double.longBitsToDouble(mid)) >= k) {
        hi = mid;
      } else {
        lo = mid;
      }
    }
    return Double.longBitsToDouble(hi);
  }

  static final double[] WORKED = {1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5};

  static Object[] boxed(double... vs) {
    Object[] out = new Object[vs.length];
    for (int i = 0; i < vs.length; i++) {
      out[i] = vs[i];
    }
    return out;
  }

  /** A fixed spread of values used at every accuracy level. */
  static Object[] spread() {
    return boxed(
        1.0, 2.0, 10.0, 0.001, -3.5, 1e300, 1e-300, Double.MAX_VALUE, -Double.MAX_VALUE,
        0x1.0p-1020, Double.MIN_NORMAL, 0.0, 123456.789, -0.5, 1.0, 1.0);
  }

  // ------------------------------------------------------------------ build.json

  private void buildCases() {
    build("spec-worked-example",
        "SPEC worked example: 1.0 x3, 1.01, 1.03 x2, 1.05, 2.0, 0, -1.5 at m=16",
        16, boxed(WORKED));
    build("empty", "no values: the bare 3-byte header", 16);
    build("only-skipped-values", "NaN and both infinities are never counted",
        16, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
    for (int m : new int[] {1, 127, 128, 16383, 16384, 32768}) {
      build("empty-m" + m, "empty sketch: the scaling factor " + m + " as a shortest varint", m);
    }

    // Zero handling.
    build("zero-positive", "exact 0 goes to the zero count", 16, 0.0);
    build("zero-negative", "-0 goes to the zero count", 16, -0.0);
    build("zero-smallest-subnormal", "4.9e-324 is below the zero threshold", 16, Double.MIN_VALUE);
    build("zero-min-normal", "the smallest normal double, positive and negative, counts as zero",
        16, Double.MIN_NORMAL, -Double.MIN_NORMAL);
    for (int m : new int[] {1, 16, 1000, 32768}) {
      double t = zeroThreshold(m);
      build("zero-threshold-m" + m,
          "t = gamma * 2.2250738585072014e-308 and -t count as zero", m, t, -t);
      build("zero-threshold-m" + m + "-next-up",
          "one ulp above t: the lowest positive bucket a value can reach, " + index(m, Math.nextUp(t)),
          m, Math.nextUp(t));
      build("zero-threshold-m" + m + "-next-up-negative",
          "one ulp beyond -t: the same bucket of the negative store", m, -Math.nextUp(t));
    }

    // Bucket boundaries: the double where floor(log(v) * s) steps to k, and the one before it.
    for (int m : new int[] {1, 16, 1024, 32768}) {
      for (int k : new int[] {1, 7, -3, 100, -2000}) {
        double v = flip(m, k);
        build("boundary-m" + m + "-k" + k,
            "first double in bucket " + k + " (" + v + ")", m, v);
        build("boundary-m" + m + "-k" + k + "-next-down",
            "one ulp below it: bucket " + (k - 1), m, Math.nextDown(v));
      }
    }
    build("boundary-m16-gamma", "gamma itself at m=16: log(v) * 50 floors to 0, not 1", 16, gamma(16));
    build("boundary-m16-gamma-next-up", "one ulp above gamma at m=16: bucket 1",
        16, Math.nextUp(gamma(16)));
    build("boundary-one-next-down", "one ulp below 1.0: bucket -1", 16, Math.nextDown(1.0));
    build("boundary-negative-values", "the same boundary pair in the negative store",
        16, -flip(16, 7), -Math.nextDown(flip(16, 7)));

    // Every ladder level, and some factors off the ladder, over the same spread of values.
    for (int m : LADDER) {
      build("ladder-m" + m, "a fixed spread of values, including the largest finite double", m, spread());
    }
    for (int m : new int[] {3, 5, 24, 100, 1000, 12345, 32767}) {
      build("general-m" + m, "the same spread at a factor off the ladder", m, spread());
    }
    for (int m : new int[] {1, 16, 32768}) {
      build("max-double-m" + m, "the largest finite double lands on hi = " + index(m, Double.MAX_VALUE),
          m, Double.MAX_VALUE, -Double.MAX_VALUE);
    }

    // Layout choice.
    build("layout-one-bucket-count-1", "one bucket of 1: sparse is 3 bytes, dense 4", 16, 1.0);
    build("layout-one-bucket-count-2", "one bucket of 2: both layouts are 4 bytes, the tie goes to dense",
        16, rep(1.0, 2));
    build("layout-two-adjacent", "buckets 0 and 1 with one value each: a tie, so dense",
        16, 1.0, flip(16, 1));
    build("layout-two-far-apart", "buckets 0 and 34: sparse", 16, 1.0, 2.0);
    build("layout-negative-store-only", "only negative values: no positive store", 16, -1.0, -2.0, -2.0);

    // Block boundaries: 15, 16, 17, 32 and 33 adjacent buckets, then sparse stores of the same sizes.
    for (int n : new int[] {15, 16, 17, 32, 33}) {
      Object[] adjacent = new Object[n];
      Object[] spaced = new Object[n];
      for (int i = 0; i < n; i++) {
        adjacent[i] = rep(flip(16, i + 1), i % 5 + 1);
        spaced[i] = flip(16, 10 * i + 1);
      }
      build("blocks-dense-" + n, n + " adjacent buckets with counts 1 to 5", 16, adjacent);
      build("blocks-sparse-" + n, n + " buckets ten apart with one value each", 16, spaced);
    }
    build("blocks-dense-empty-middle",
        "two clusters of large counts 40 buckets apart: a wholly empty block between them",
        16, rep(flip(16, 1), 1000), rep(flip(16, 2), 1000), rep(flip(16, 41), 1000),
        rep(flip(16, 42), 1000));

    // Count widths.
    build("repeat-wide-count", "dense store, width 20", 16, rep(1.0, 1000000), rep(1.03, 3));
    for (int w : new int[] {1, 7, 8, 9, 16, 31, 32, 33, 55}) {
      build("count-2-pow-" + w + "-minus-1", "a count of 2^" + w + " - 1 fits in " + w + " bits",
          16, rep(1.0, (1L << w) - 1));
      build("count-2-pow-" + w, "a count of 2^" + w + " needs " + (w + 1) + " bits",
          16, rep(1.0, 1L << w));
    }
    build("count-largest", "the largest count, 2^56 - 1, in one bucket and in the zero count",
        16, rep(1.0, MAX_COUNT), rep(0.0, MAX_COUNT), rep(-1.0, MAX_COUNT));
    build("zero-count-two-byte-varint", "a zero count of 300", 16, rep(0.0, 300));

    // Larger mixed inputs.
    Object[] integers = new Object[100];
    for (int i = 0; i < 100; i++) {
      integers[i] = (double) (i + 1);
    }
    build("integers-1-to-100", "the integers 1 to 100 at 1%", 16, integers);
    build("integers-1-to-100-m256", "the integers 1 to 100 at m=256", 256, integers);
    List<Object> powers = new ArrayList<>();
    for (int e = -1022; e <= 1023; e += 73) {
      powers.add(Math.scalb(1.0, e));
      powers.add(-Math.scalb(1.5, e));
    }
    build("powers-of-two", "powers of two across the whole double range, both signs", 16, powers.toArray());
    build("powers-of-two-m1", "the same at the coarsest level", 1, powers.toArray());
    Object[] mixed = new Object[400];
    for (int i = 0; i < 400; i++) {
      double v = 0.01 + i * 0.37;
      mixed[i] = i % 7 == 0 ? -v : i % 11 == 0 ? 0.0 : v;
    }
    build("mixed-400", "400 values 0.01 + 0.37 i, some negated and some zero", 16, mixed);
  }

  // ------------------------------------------------------------------ accept.json

  private void accept(String name, String note, Object sketch) {
    add("accept", name, "decode", note, null, "sketch", sketch.toString());
  }

  private void acceptCases() {
    // All of these describe one value in bucket 0, canonically 01 02 10 01 00 00.
    accept("dense-when-sparse-is-smaller", "layout choice is not the smaller one", "01 04 10 01 00 01 01");
    accept("wide-block", "width 3 for a largest value of 1", "01 04 10 01 00 03 01");
    accept("padding-bits-set", "width 1, one value, the 7 unused bits are set and ignored",
        "01 04 10 01 00 01 ff");
    accept("dense-empty-end-buckets", "dense n=3 from index -1 with counts 0, 1, 0", "01 04 10 03 01 01 02");
    accept("long-varint-m", "m = 16 written in two bytes", "01 02 90 00 01 00 00");
    accept("long-varint-k", "k = 1 written in three bytes", "01 02 10 81 80 00 00 00");
    accept("long-varint-first", "first = 0 written in ten bytes",
        "01 02 10 01 80 80 80 80 80 80 80 80 80 00 00");
    accept("long-varint-n", "dense n = 1 written in two bytes", "01 04 10 81 00 00 01 01");
    accept("wide-sparse-count-block", "sparse count - 1 = 0 written at width 8", "01 02 10 01 00 08 00");
    accept("widest-block", "sparse count - 1 = 0 written at width 56", "01 02 10 01 00 38 00 00 00 00 00 00 00");
    accept("long-varint-zero-count", "zero count 1 written in two bytes", "01 20 10 81 00");
    accept("long-varint-zero-count-ten-bytes", "zero count 1 written in ten bytes",
        "01 20 10 81 80 80 80 80 80 80 80 80 00");
    accept("sparse-on-a-tie", "buckets 0 and 1, one value each, written sparse although dense ties",
        "01 02 10 02 00 00 00");
    accept("wide-gap-block", "buckets 0 and 34 with the gap of 33 written at width 8, not 6",
        "01 02 10 02 00 08 21 00");
    accept("dense-leading-and-trailing-zeros",
        "dense n=20 from index -5: only index 0 holds a count, of 3; the second block has width 0", "01 04 10 14 09 02 00 0c 00 00 00");
    accept("dense-width-0-block-then-count",
        "dense n=17: a width-0 block of 16 zeros, then one bucket of 1 at index 16",
        "01 04 10 11 00 00 01 01");
    accept("padding-bits-in-shared-byte", "dense n=3 at width 2, counts 1, 2, 3; the top two bits are padding",
        "01 04 10 03 00 02 f9");
    accept("negative-store-dense", "the negative store in the dense layout, one bucket of 1",
        "01 10 10 01 00 01 01");
    accept("worked-example-dense", "the SPEC worked example with both stores written dense",
        "01 34 10 01 23 00 03 54 00 00 00 00 00 00 01 04 01 28 01 01");
  }

  // ------------------------------------------------------------------ reject.json

  private void reject(String name, String note, String error, Object sketch) {
    add("reject", name, "decode", note, error, "sketch", sketch.toString());
  }

  private void rejectCases() {
    final int sparse = 0x02;
    final int dense = 0x04;
    final long lo = -35420; // at m = 16
    final long hi = 35489;

    reject("version-0", "version byte 0", "version", "00 00 10");
    reject("version-2", "version byte is not 1", "version", "02 00 10");
    reject("flag-bit-0", "double counts are reserved", "reserved_flag", "01 01 10");
    reject("flag-bit-6", "reserved flag bit 6", "reserved_flag", "01 40 10");
    reject("flag-bit-7", "reserved flag bit 7", "reserved_flag", "01 80 10");
    reject("store-code-3", "positive store code 3", "store_code", "01 06 10 01 00 00");
    reject("store-code-3-negative", "negative store code 3", "store_code", "01 18 10 01 00 00");

    reject("m-zero", "scaling factor 0", "factor_range", "01 00 00");
    reject("m-32769", "scaling factor above the cap", "factor_range", "01 00 81 80 02");
    reject("m-2-pow-64-minus-1", "scaling factor 2^64 - 1", "factor_range",
        "01 00 ff ff ff ff ff ff ff ff ff 01");

    reject("varint-11-bytes", "zero count varint runs past 10 bytes", "varint",
        "01 20 10 80 80 80 80 80 80 80 80 80 80 01");
    reject("varint-11-bytes-m", "scaling factor varint runs past 10 bytes", "varint",
        "01 00 80 80 80 80 80 80 80 80 80 80 00");
    reject("varint-overflows-64-bits", "tenth byte carries more than bit 63", "varint",
        "01 00 80 80 80 80 80 80 80 80 80 02");

    reject("width-57", "dense block width above 56", "width", "01 04 10 01 00 39 01 00 00 00 00 00 00 00");
    reject("width-255", "dense block width 255", "width", "01 04 10 01 00 ff");
    reject("width-57-sparse-counts", "sparse count block width 57", "width",
        "01 02 10 01 00 39 00 00 00 00 00 00 00 00");
    reject("width-57-sparse-gaps", "sparse gap block width 57", "width",
        "01 02 10 02 00 39 00 00 00 00 00 00 00 00 00");

    reject("truncated-empty", "only the version byte", "truncated", "01");
    reject("truncated-no-factor", "ends after the flags", "truncated", "01 00");
    reject("truncated-varint", "scaling factor varint has no last byte", "truncated", "01 00 80");
    reject("truncated-zero-count", "zero count flagged but absent", "truncated", "01 20 10");
    reject("truncated-no-store", "sparse store flagged but absent", "truncated", "01 02 10");
    reject("truncated-store", "sparse store ends after k", "truncated", "01 02 10 01");
    reject("truncated-no-count-block", "sparse store ends after first", "truncated", "01 02 10 01 00");
    reject("truncated-block-data", "dense block of width 8 has no data byte", "truncated", "01 04 10 01 00 08");
    reject("truncated-gaps-only", "sparse k=2 has its gap block but no count block", "truncated",
        "01 02 10 02 00 00");
    reject("truncated-negative-store", "positive store complete, negative store flagged but absent",
        "truncated", "01 0a 10 01 00 00");
    reject("truncated-worked-example", "the SPEC worked example without its last byte", "truncated",
        "01 2a 10 01 04 00 05 00 7c 02 07 01 28");

    reject("size-dense-33-of-2-bytes", "dense n = 33 with 2 bytes left: more than 16 times", "truncated",
        "01 04 10 21 00 00");
    reject("size-dense-32-of-2-bytes", "dense n = 32 with 2 bytes left passes the size check, then ends early",
        "truncated", "01 04 10 20 00 00");
    reject("size-sparse-17-of-1-byte", "sparse k = 17 with 1 byte left", "truncated", "01 02 10 11 00");
    reject("size-dense-huge-n", "dense n = 2^64 - 1 must fail before anything is sized by n", "truncated",
        "01 04 10 ff ff ff ff ff ff ff ff ff 01 00 00");
    reject("size-sparse-huge-k", "sparse k = 2^63 must fail before anything is sized by k", "truncated",
        "01 02 10 80 80 80 80 80 80 80 80 80 01 00 00");

    reject("trailing-byte", "one byte after an empty sketch", "trailing_bytes", "01 00 10 00");
    reject("trailing-byte-after-store", "one byte after the SPEC worked example", "trailing_bytes",
        "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00 00");

    reject("zero-count-0", "zero count present but 0", "empty_part", "01 20 10 00");
    reject("dense-n-0", "dense store with n = 0", "empty_part", "01 04 10 00 00");
    reject("sparse-k-0", "sparse store with k = 0", "empty_part", "01 02 10 00 00");

    reject("dense-all-zero", "dense n=1 at width 0", "dense_all_zero", "01 04 10 01 00 00");
    reject("dense-all-zero-two-blocks", "dense n=17, both blocks width 0", "dense_all_zero",
        "01 04 10 11 00 00 00");
    reject("dense-all-zero-wide-block", "dense n=2 at width 3 with zero data", "dense_all_zero",
        "01 04 10 02 00 03 00");

    reject("zero-count-2-pow-56", "zero count of exactly 2^56", "count_limit",
        "01 20 10 80 80 80 80 80 80 80 80 01");
    reject("zero-count-2-pow-63", "zero count of 2^63", "count_limit",
        "01 20 10 80 80 80 80 80 80 80 80 80 01");
    reject("sparse-count-2-pow-56", "sparse count - 1 = 2^56 - 1, so the count is 2^56", "count_limit",
        "01 02 10 01 00 38 ff ff ff ff ff ff ff");

    reject("index-first-below-lo", "sparse first index lo - 1 = -35421 at m=16", "index_range",
        header(sparse, 16).varint(1).zigzag(lo - 1).raw(0));
    reject("index-first-above-hi", "sparse first index hi + 1 = 35490 at m=16", "index_range",
        header(sparse, 16).varint(1).zigzag(hi + 1).raw(0));
    reject("index-first-above-hi-negative-dense", "negative dense store starting at hi + 1", "index_range",
        header(dense << 2, 16).varint(1).zigzag(hi + 1).raw(1, 1));
    reject("index-2-pow-31", "sparse first index 2^31", "index_range", "01 02 10 01 80 80 80 80 10 00");
    reject("index-first-int64-min", "sparse first index -2^63", "index_range",
        header(sparse, 16).varint(1).zigzag(Long.MIN_VALUE).raw(0));
    reject("index-first-int64-max", "sparse first index 2^63 - 1", "index_range",
        header(sparse, 16).varint(1).zigzag(Long.MAX_VALUE).raw(0));
    reject("index-dense-last-above-hi", "dense n = 2 starting at hi: the last index is hi + 1", "index_range",
        header(dense, 16).varint(2).zigzag(hi).raw(1, 3));
    reject("index-sparse-gap-past-hi", "sparse first = hi, then a gap of 0 reaches hi + 1", "index_range",
        header(sparse, 16).varint(2).zigzag(hi).raw(0, 0));
    reject("index-sparse-gap-lo-to-hi-plus-1", "sparse first = lo, then a gap of 70,909 reaches hi + 1",
        "index_range", header(sparse, 16).varint(2).zigzag(lo).raw(0x11, 0xfd, 0x14, 0x01, 0));
    reject("index-sparse-largest-gap", "a gap of 2^56 - 1 must not overflow the reader's arithmetic",
        "index_range", header(sparse, 16).varint(2).zigzag(0).raw(0x38).repeat(7, 0xff).raw(0));
    reject("index-valid-at-m16-not-m1", "index 3000 is fine at m=16 but above hi = 2218 at m=1",
        "index_range", header(sparse, 1).varint(1).zigzag(3000).raw(0));

    // 129 sparse buckets of 2^56 - 1 each: 8 width-0 gap blocks, then 9 count blocks at width 56.
    Bytes overflow = header(sparse, 16).varint(129).zigzag(0).repeat(8, 0);
    for (int left = 129; left > 0; left -= Math.min(16, left)) {
      overflow.raw(56);
      for (int i = 0; i < Math.min(16, left); i++) {
        overflow.raw(0xfe).repeat(6, 0xff);
      }
    }
    reject("total-above-2-pow-63-minus-1", "129 buckets of 2^56 - 1: the total passes 2^63 - 1",
        "total_overflow", overflow);
  }

  // ------------------------------------------------------------------ query.json

  private void query(String name, String note, String error, String sketch, double... qs) {
    List<Object> quantiles = new ArrayList<>();
    for (double q : qs) {
      quantiles.add(d(q));
    }
    add("query", name, "query", note, error, "sketch", sketch, "quantiles", quantiles);
  }

  private void queryCases() {
    final double[] usual = {0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0};
    String worked = sk(16, boxed(WORKED));

    query("spec-worked-example", "q = 0, 0.25, 0.5, 0.9, 1 -> -1.5067, 1.0100, 1.0100, 1.0512, 1.9936",
        null, worked, 0.0, 0.25, 0.5, 0.9, 1.0);
    query("empty", "no values: every quantile is NULL", null, sk(16), 0.0, 0.5, 1.0);
    query("empty-m1", "an empty sketch still reports its accuracy, about 16% at m=1", null, sk(1), 0.5);
    query("q-above-1", "q = 1 + one ulp", "invalid_quantile", sk(16, 1.0), Math.nextUp(1.0));
    query("q-below-0", "q = the smallest negative double", "invalid_quantile", sk(16, 1.0), -Double.MIN_VALUE);
    query("q-nan", "q = NaN", "invalid_quantile", sk(16, 1.0), Double.NaN);
    query("q-infinity", "q = Infinity", "invalid_quantile", sk(16, 1.0), Double.POSITIVE_INFINITY);
    query("empty-q-above-1", "an invalid q is an error even on an empty sketch", "invalid_quantile",
        sk(16), Math.nextUp(1.0));
    query("empty-q-nan", "q = NaN on an empty sketch is an error, not NULL", "invalid_quantile",
        sk(16), Double.NaN);
    query("empty-q-negative", "q = -0.5 on an empty sketch is an error, not NULL", "invalid_quantile",
        sk(16), -0.5);
    query("empty-q-negative-zero", "q = -0 is a valid 0, so an empty sketch returns NULL", null,
        sk(16), -0.0);
    query("q-negative-zero", "q = -0 is 0", null, worked, -0.0);
    query("q-tiny-and-nearly-1", "q one ulp above 0 and one ulp below 1", null, worked,
        Double.MIN_VALUE, Math.nextDown(1.0));

    query("single-value", "one value: every q returns its bucket", null, sk(16, 42.0), usual);
    query("zero-only", "only zeros: every q returns +0", null, sk(16, rep(0.0, 5)), usual);
    query("negative-only", "only negative values: the walk starts at the highest index", null,
        sk(16, -1.0, -10.0, -100.0, -1000.0), usual);
    query("walk-order", "-100, -1, 0, 1, 100: negative store from the top, zero, positive store from the bottom",
        null, sk(16, -100.0, -1.0, 0.0, 1.0, 100.0), 0.0, 0.25, 0.5, 0.75, 1.0);
    query("two-values-median", "N = 2, q = 0.5: rank 0.5 stops at the first bucket", null,
        sk(16, 1.0, 100.0), 0.5, Math.nextUp(0.5), 1.0);
    query("rank-exactly-on-a-boundary", "N = 5 with counts 2, 3: q = 0.25 gives rank 1.0, still the first bucket; "
        + "q = 0.5 gives rank 2.0, the second", null, sk(16, rep(1.0, 2), rep(100.0, 3)), 0.25, 0.5);

    for (int m : LADDER) {
      query("ladder-m" + m, "the fixed spread of values at m=" + m, null, sk(m, spread()), usual);
    }
    for (int m : new int[] {3, 100, 12345, 32767}) {
      query("general-m" + m, "the fixed spread at a factor off the ladder", null, sk(m, spread()), usual);
    }

    // The top bucket: exp(hi / s) * c overflows for about half of all m and is then reported
    // as the largest finite double.
    for (int m : new int[] {1, 2, 4, 8, 16, 32, 64, 3, 1000, 32768}) {
      query("top-bucket-m" + m, "the largest finite double, both signs: the reported value must be finite",
          null, sk(m, Double.MAX_VALUE, -Double.MAX_VALUE), 0.0, 1.0);
    }
    for (int m : new int[] {1, 16, 32768}) {
      query("bottom-bucket-m" + m, "the smallest value above the zero threshold, both signs", null,
          sk(m, Math.nextUp(zeroThreshold(m)), -Math.nextUp(zeroThreshold(m))), 0.0, 1.0);
    }

    // Totals too large for a double to count exactly.
    query("total-above-2-pow-53-last-bucket",
        "N - 1 = 2^54 + 2 is exact, but the final running total 2^54 + 3 rounds down to it, so at q = 1 "
            + "no bucket exceeds the rank and the walk falls back to its last bucket",
        null, sk(16, rep(1.0, (1L << 54) + 2), 1000.0), 0.0, 0.5, 1.0);
    query("total-above-2-pow-53-zero-last",
        "the same fallback when the zero count is the last part of the walk",
        null, sk(16, rep(-1.0, (1L << 54) + 2), 0.0), 1.0);
    query("total-above-2-pow-53-negative-last",
        "the same fallback when the walk ends inside the negative store",
        null, sk(16, rep(-1000.0, (1L << 54) + 2), -1.0), 1.0);
    query("total-2-pow-63-minus-1", "the largest total, 2^63 - 1, in 128 buckets and the zero count",
        null, largestTotal(127), usual);
    query("large-counts", "counts of 2^40 and 3 x 2^40", null,
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)), 0.0, 0.25, Math.nextDown(0.25), 0.5, 1.0);

    Object[] integers = new Object[100];
    for (int i = 0; i < 100; i++) {
      integers[i] = (double) (i + 1);
    }
    query("integers-1-to-100", "the integers 1 to 100 at 1%", null, sk(16, integers),
        0.0, 0.01, 0.05, 0.1, 0.25, 0.5, 0.75, 0.9, 0.95, 0.99, 0.999, 1.0);
  }

  /** 128 buckets of 2^56 - 1 (2^63 - 128 in all) plus a zero count. */
  static String largestTotal(long zeros) {
    List<Object> vs = new ArrayList<>();
    for (int i = 0; i < 128; i++) {
      vs.add(rep(Math.scalb(1.0, i), MAX_COUNT));
    }
    if (zeros > 0) {
      vs.add(rep(0.0, zeros));
    }
    return sk(16, vs.toArray());
  }

  // ------------------------------------------------------------------ merge.json

  private void merge(String name, String note, String error, String a, String b) {
    add("merge", name, "merge", note, error, "a", a, "b", b);
  }

  private void mergeCases() {
    String worked = sk(16, boxed(WORKED));

    merge("fold-32-into-16", "the SPEC worked example at m=16 and the same values at m=32: "
        + "m=32 buckets 0, 2, 4, 69 fold to 0, 1, 2, 34; every count doubles", null,
        worked, sk(32, boxed(WORKED)));
    merge("factors-16-and-24", "neither factor divides the other", "incompatible_factors",
        sk(16, 1.0), sk(24, 1.0, 1.5));
    merge("factors-2-and-3", "neither factor divides the other", "incompatible_factors",
        sk(2, 1.0), sk(3, 1.0));
    merge("factors-empty-16-and-24", "two empty sketches still cannot merge across 16 and 24",
        "incompatible_factors", sk(16), sk(24));

    merge("equal-with-itself", "the worked example with itself: every count doubles", null, worked, worked);
    merge("equal-disjoint", "equal factors, no bucket in common", null,
        sk(16, 1.0, 2.0, 3.0), sk(16, 10.0, 20.0, -5.0));
    merge("equal-overlapping", "equal factors, shared buckets add", null,
        sk(16, 1.0, 2.0, 2.0, 0.0, -7.0), sk(16, 2.0, 3.0, 0.0, 0.0, -7.0));
    merge("equal-sparse-becomes-dense", "two sparse stores that interleave into a dense one", null,
        sk(16, flip(16, 1), flip(16, 3), flip(16, 5)), sk(16, flip(16, 2), flip(16, 4), flip(16, 6)));
    merge("empty-and-empty", "two empty sketches", null, sk(16), sk(16));
    merge("empty-and-full", "an empty sketch changes nothing", null, sk(16), worked);
    merge("empty-coarser", "an empty m=4 sketch still drags the result down to m=4", null, sk(4), worked);
    merge("empty-finer", "an empty m=64 sketch changes nothing", null, sk(64), worked);
    merge("empty-16-and-32", "two empty sketches at 16 and 32 give an empty sketch at 16", null,
        sk(16), sk(32));
    merge("zero-counts-add", "only zero counts", null, sk(16, rep(0.0, 3)), sk(16, rep(0.0, 4)));
    merge("positive-and-negative", "one sketch with only positive values, one with only negative", null,
        sk(16, 1.0, 2.0), sk(16, -1.0, -2.0));

    // Folding.
    merge("fold-negative-indexes", "values below 1 at m=32 fold with floor(j / 2), toward minus infinity",
        null, sk(16, 0.5), sk(32, flip(32, -1), flip(32, -2), flip(32, -3), flip(32, -4), flip(32, 3)));
    merge("fold-k3", "m=48 folds into m=16 with k = 3", null, sk(16, 1.0), sk(48, spread()));
    merge("fold-k7-off-ladder", "m=21 folds into m=3 with k = 7", null, sk(3, 1.0), sk(21, spread()));
    merge("fold-32768-into-1", "the finest level folds into the coarsest, k = 32768", null,
        sk(1, spread()), sk(32768, spread()));
    merge("fold-both-ladder-64-into-4", "ladder levels 64 and 4 over the same spread", null,
        sk(64, spread()), sk(4, spread()));
    merge("fold-collapses-buckets", "eight adjacent m=128 buckets fold into one m=16 bucket", null,
        sk(16), sk(128, flip(128, 8), flip(128, 9), flip(128, 10), flip(128, 11), flip(128, 12),
            flip(128, 13), flip(128, 14), flip(128, 15)));
    merge("fold-top-bucket", "the largest finite double folds from hi at m=1024 to hi at m=16", null,
        sk(16, 1.0), sk(1024, Double.MAX_VALUE, -Double.MAX_VALUE));

    // Folding the lowest reachable fine bucket can land on lo, one below anything a direct value
    // reaches at the coarser factor.
    int found = 0;
    for (int coarse = 1; coarse <= 64 && found < 3; coarse++) {
      for (int k = 2; k <= 64 && found < 3; k++) {
        int fine = coarse * k;
        long folded = Math.floorDiv(index(fine, Math.nextUp(zeroThreshold(fine))), (long) k);
        if (folded == index(coarse, Double.MIN_NORMAL)
            && index(coarse, Math.nextUp(zeroThreshold(coarse))) > folded) {
          merge("fold-reaches-lo-m" + fine + "-into-m" + coarse,
              "the lowest bucket a value reaches at m=" + fine + " folds to lo = " + folded + " at m="
                  + coarse + ", below every bucket a direct value reaches there",
              null, sk(coarse, 1.0), sk(fine, Math.nextUp(zeroThreshold(fine))));
          found++;
        }
      }
    }
    if (found == 0) {
      throw new AssertionError("no factor pair folds onto lo");
    }

    // Limits.
    merge("count-limit-bucket", "2^56 - 1 plus 1 in one bucket", "count_limit",
        sk(16, rep(1.0, MAX_COUNT)), sk(16, 1.0));
    merge("count-limit-bucket-largest-allowed", "2^56 - 2 plus 1 is the largest count", null,
        sk(16, rep(1.0, MAX_COUNT - 1)), sk(16, 1.0));
    merge("count-limit-zero-count", "2^56 - 1 plus 1 in the zero count", "count_limit",
        sk(16, rep(0.0, MAX_COUNT)), sk(16, 0.0));
    merge("count-limit-negative-store", "2^56 - 1 plus 1 in a negative bucket", "count_limit",
        sk(16, rep(-1.0, MAX_COUNT)), sk(16, -1.0));
    merge("count-limit-through-folding",
        "two m=32 buckets that each fit fold into one m=16 bucket that does not", "count_limit",
        sk(16), sk(32, rep(flip(32, 2), MAX_COUNT), flip(32, 3)));
    merge("total-largest-allowed", "2^63 - 2 plus 1 reaches the largest total", null,
        largestTotal(126), sk(16, 0.0));
    merge("total-overflow", "2^63 - 1 plus 1", "total_overflow", largestTotal(127), sk(16, -1.0));
    Object[] quarter = new Object[128];
    for (int i = 0; i < 128; i++) {
      quarter[i] = rep(Math.scalb(1.0, i), 1L << 55);
    }
    merge("total-overflow-with-itself", "128 buckets of 2^55 are 2^62; merged with itself that is 2^63",
        "total_overflow", sk(16, quarter), sk(16, quarter));
  }

  // ------------------------------------------------------------------ accuracy.json

  private void accuracy(String name, String note, String error, double alpha) {
    add("accuracy", name, "choose_m", note, error, "accuracy", d(alpha));
  }

  private static boolean wouldFail(double alpha) {
    try {
      EulerSketch.scalingFactorFor(alpha);
      return false;
    } catch (IllegalArgumentException e) {
      return true;
    }
  }

  private void accuracyCases() {
    accuracy("one-percent", "alpha = 0.01", null, 0.01);
    accuracy("tenth-percent", "alpha = 0.001", null, 0.001);
    accuracy("five-percent", "alpha = 0.05", null, 0.05);
    accuracy("sixteen-percent", "alpha = 0.16 is just coarser than m = 1 needs", null, 0.16);
    accuracy("fifteen-percent", "alpha = 0.15", null, 0.15);
    accuracy("half", "alpha = 0.5: anything this coarse gives m = 1", null, 0.5);
    accuracy("nearly-one", "alpha one ulp below 1", null, Math.nextDown(1.0));

    // The accuracy each ladder level itself reports, and its neighbours one ulp either side.
    for (int m : LADDER) {
      double a = new EulerSketch(m).relativeAccuracy();
      // A level's own accuracy maps back to that level; one ulp finer needs the next m, which
      // past the cap is an error.
      for (double alpha : new double[] {a, Math.nextUp(a), Math.nextDown(a)}) {
        String suffix = alpha == a ? "" : alpha > a ? "-next-up" : "-next-down";
        String note = alpha == a ? "the accuracy that m=" + m + " itself reports gives m=" + m
            : alpha > a ? "one ulp coarser than that" : "one ulp finer than that";
        accuracy("ladder-m" + m + suffix, note, wouldFail(alpha) ? "invalid_accuracy" : null, alpha);
      }
    }

    // The finest accuracy that still fits under the cap, found by bisection.
    long lo = Double.doubleToLongBits(1e-7);
    long hi = Double.doubleToLongBits(1e-5);
    while (hi - lo > 1) {
      long mid = lo + (hi - lo) / 2;
      boolean ok = !wouldFail(Double.longBitsToDouble(mid));
      if (ok) {
        hi = mid;
      } else {
        lo = mid;
      }
    }
    accuracy("finest-allowed", "the smallest alpha whose m is still 32,768: the accuracy m=32,768 reports", null, Double.longBitsToDouble(hi));
    accuracy("finest-allowed-next-down", "one ulp finer: no allowed m is that accurate", "invalid_accuracy",
        Double.longBitsToDouble(lo));

    accuracy("error-zero", "alpha = 0", "invalid_accuracy", 0.0);
    accuracy("error-negative-zero", "alpha = -0", "invalid_accuracy", -0.0);
    accuracy("error-negative", "alpha = -0.01", "invalid_accuracy", -0.01);
    accuracy("error-one", "alpha = 1", "invalid_accuracy", 1.0);
    accuracy("error-above-one", "alpha = 2", "invalid_accuracy", 2.0);
    accuracy("error-nan", "alpha = NaN", "invalid_accuracy", Double.NaN);
    accuracy("error-infinity", "alpha = Infinity", "invalid_accuracy", Double.POSITIVE_INFINITY);
    accuracy("error-too-fine", "alpha = 1e-9 needs m far above 32,768", "invalid_accuracy", 1e-9);
    accuracy("error-subnormal", "alpha = 4.9e-324, the smallest positive double",
        "invalid_accuracy", Double.MIN_VALUE);
    accuracy("error-1e-17", "alpha = 1e-17", "invalid_accuracy", 1e-17);
  }

  // ------------------------------------------------------------------ level.json

  private void levelCases() {
    for (int level = 1; level <= 16; level++) {
      int m = 1 << (level - 1);
      add("level", "level-" + level, "level_to_m",
          "accuracy level " + level + " is m = 2^" + (level - 1) + " = " + m, null,
          "accuracy_level", Integer.toString(level));
    }
    for (String bad : new String[] {"0", "17", "-1", "32", "32768", "2147483647", "-2147483648",
        "4294967301"}) {
      add("level", "error-level-" + bad.replace("-", "minus-"), "level_to_m",
          bad.equals("4294967301")
              ? "2^32 + 5 must not wrap around to level 5"
              : bad.equals("32") || bad.equals("32768")
                  ? bad + " is a scaling factor, not a level: levels stop at 16"
                  : "level " + bad + " is outside 1 to 16",
          "invalid_accuracy_level", "accuracy_level", bad);
    }

    for (int level = 1; level <= 16; level++) {
      int m = 1 << (level - 1);
      add("level", "of-empty-m" + m, "level_of",
          "an empty sketch with m = " + m + " reports level " + level, null, "sketch", sk(m));
    }
    add("level", "of-worked-example", "level_of", "the worked example is at m = 16: level 5", null,
        "sketch", sk(16, boxed(WORKED)));
    for (int m : new int[] {3, 24, 100, 160, 32767}) {
      add("level", "of-off-ladder-m" + m, "level_of",
          "m = " + m + " is not a power of two, so the sketch has no level", null,
          "sketch", sk(m, 1.0));
    }

    for (int level = 1; level <= 16; level++) {
      double a = LadderEulerSketch.accuracyOfLevel(level);
      add("level", "choose-level-" + level, "choose_level",
          "the accuracy level " + level + " itself reports gives level " + level, null,
          "accuracy", d(a));
      add("level", "choose-level-" + level + "-next-up", "choose_level",
          "one ulp coarser than that still needs level " + level
              + ", except at level 1, where anything coarser gives level 1 too",
          null, "accuracy", d(Math.nextUp(a)));
      add("level", "choose-level-" + level + "-next-down", "choose_level",
          level < 16 ? "one ulp finer than that needs level " + (level + 1)
              : "one ulp finer than level 16: no level is that accurate",
          level < 16 ? null : "invalid_accuracy", "accuracy", d(Math.nextDown(a)));
    }
    add("level", "choose-one-percent", "choose_level",
        "alpha = 0.01 is a little coarser than level 5 reports, so level 5", null, "accuracy", d(0.01));
    add("level", "choose-tenth-percent", "choose_level",
        "alpha = 0.001 needs m = 160, which rounds up to level 9 (m = 256)", null, "accuracy", d(0.001));
    add("level", "choose-half", "choose_level", "alpha = 0.5 gives level 1", null, "accuracy", d(0.5));
    add("level", "choose-error-zero", "choose_level", "alpha = 0", "invalid_accuracy", "accuracy", d(0.0));
    add("level", "choose-error-one", "choose_level", "alpha = 1", "invalid_accuracy", "accuracy", d(1.0));
    add("level", "choose-error-nan", "choose_level", "alpha = NaN", "invalid_accuracy", "accuracy", d(Double.NaN));
    add("level", "choose-error-too-fine", "choose_level", "alpha = 1e-9", "invalid_accuracy",
        "accuracy", d(1e-9));
  }

  // ------------------------------------------------------------------ convert.json

  private void integer(String name, String note, long value) {
    add("convert", name, "convert_integer", note, null, "integer", Long.toString(value));
  }

  private void decimal(String name, String note, String unscaled, int scale) {
    add("convert", name, "convert_decimal", note, null,
        "unscaled", unscaled, "scale", Integer.toString(scale));
  }

  private void convertCases() {
    integer("integer-zero", "0", 0);
    integer("integer-one", "1", 1);
    integer("integer-minus-one", "-1", -1);
    integer("integer-2-pow-53", "2^53, the last whole number before doubles skip", 1L << 53);
    integer("integer-2-pow-53-plus-1", "2^53 + 1 is a tie: it goes to the even neighbour, 2^53",
        (1L << 53) + 1);
    integer("integer-2-pow-53-plus-2", "2^53 + 2 is exact", (1L << 53) + 2);
    integer("integer-2-pow-53-plus-3", "2^53 + 3 is a tie: it goes up to the even neighbour, 2^53 + 4",
        (1L << 53) + 3);
    integer("integer-minus-2-pow-53-minus-1", "-(2^53 + 1): ties round the same way for negatives",
        -((1L << 53) + 1));
    integer("integer-max", "2^63 - 1 rounds up to 2^63", Long.MAX_VALUE);
    integer("integer-min", "-2^63 is exact", Long.MIN_VALUE);
    integer("integer-above-half", "2^62 + 2^9 + 1 is just above a tie and rounds up",
        (1L << 62) + (1L << 9) + 1);
    integer("integer-below-half", "2^62 + 2^9 - 1 is just below a tie and rounds down",
        (1L << 62) + (1L << 9) - 1);
    integer("integer-tie-to-even-down", "2^62 + 2^9 is a tie: down to the even 2^62", (1L << 62) + (1L << 9));
    integer("integer-tie-to-even-up", "2^62 + 3 * 2^9 is a tie: up to the even 2^62 + 2^11",
        (1L << 62) + 3 * (1L << 9));
    Random random = new Random(20261204L);
    for (int i = 0; i < 24; i++) {
      long v = random.nextLong() >> random.nextInt(11);
      integer("integer-spread-" + i, "a 54 to 64-bit whole number", v);
    }

    decimal("decimal-zero", "0", "0", 0);
    decimal("decimal-zero-scaled", "0.000: zero at any scale is +0", "0", 3);
    decimal("decimal-zero-huge-scale", "0 with scale -2147483648 is still 0", "0", Integer.MIN_VALUE);
    decimal("decimal-one", "1", "1", 0);
    decimal("decimal-1.01", "1.01", "101", 2);
    decimal("decimal-minus-1.5", "-1.5", "-15", 1);
    decimal("decimal-0.1", "0.1", "1", 1);
    decimal("decimal-0.1-38-digits", "0.1 written with 38 digits", "10000000000000000000000000000000000000", 38);
    decimal("decimal-trailing-zeros", "1.0100 equals 1.01", "10100", 4);
    decimal("decimal-negative-scale", "12 with scale -3 is 12000", "12", -3);
    decimal("decimal-1e22", "1e22, the largest power of ten a double holds exactly", "1", -22);
    decimal("decimal-1e23", "1e23 is not exact", "1", -23);
    decimal("decimal-123456.789", "123456.789", "123456789", 3);
    decimal("decimal-38-nines", "the largest 38-digit whole number", "99999999999999999999999999999999999999", 0);
    decimal("decimal-38-nines-scale-38", "0.99999999999999999999999999999999999999 rounds to 1",
        "99999999999999999999999999999999999999", 38);
    decimal("decimal-minus-38-nines", "the smallest 38-digit whole number", "-99999999999999999999999999999999999999", 0);
    decimal("decimal-1e-38", "the smallest positive decimal(38, 38)", "1", 38);
    decimal("decimal-tie-to-even", "2^53 + 1 exactly: a tie, down to the even 2^53", "9007199254740993", 0);
    decimal("decimal-just-above-tie", "2^53 + 1 plus 1e-22: above the tie, so up",
        "90071992547409930000000000000000000001", 22);
    decimal("decimal-just-below-tie", "2^53 + 1 minus 1e-22: below the tie, so down",
        "90071992547409929999999999999999999999", 22);
    decimal("decimal-tie-fraction", "1 + 2^-53 exactly, a tie that goes down to the even 1.0",
        new BigDecimal(1.0).add(new BigDecimal(0x1.0p-53)).unscaledValue().toString(), 53);
    decimal("decimal-tie-fraction-up", "1 + 3 * 2^-53 exactly, a tie that goes up to the even 1 + 2^-51",
        new BigDecimal(1.0).add(new BigDecimal(0x1.8p-52)).unscaledValue().toString(), 53);
    decimal("decimal-largest-double", "the shortest spelling of the largest double", "17976931348623157", -292);
    decimal("decimal-below-overflow-tie", "just below halfway from the largest double to 2^1024: finite",
        "179769313486231580793", -288);
    decimal("decimal-above-overflow-tie", "just above that halfway point: too large, so skipped",
        "179769313486231580794", -288);
    decimal("decimal-overflow-tie", "exactly halfway, 2^1024 - 2^970: the tie goes up, so skipped",
        BigInteger.ONE.shiftLeft(1024).subtract(BigInteger.ONE.shiftLeft(970)).toString(), 0);
    decimal("decimal-minus-above-overflow-tie", "the same, negative: skipped",
        "-179769313486231580794", -288);
    decimal("decimal-1e308", "1e308 is finite", "1", -308);
    decimal("decimal-1e309", "1e309 is too large: skipped", "1", -309);
    decimal("decimal-huge-negative-scale", "1 with scale -2147483648: skipped, without building the number",
        "1", Integer.MIN_VALUE);
    decimal("decimal-smallest-normal", "the smallest normal double", "22250738585072014", 324);
    decimal("decimal-smallest-subnormal", "4.9e-324, the smallest subnormal double", "49", 325);
    decimal("decimal-3e-324", "3e-324 rounds up to the smallest subnormal", "3", 324);
    decimal("decimal-2e-324", "2e-324 rounds down to zero", "2", 324);
    decimal("decimal-minus-2e-324", "-2e-324 rounds to negative zero", "-2", 324);
    BigDecimal halfMin = new BigDecimal(Double.MIN_VALUE).divide(new BigDecimal(2));
    decimal("decimal-half-smallest-subnormal", "2^-1075 exactly: a tie that goes to the even side, zero",
        halfMin.unscaledValue().toString(), halfMin.scale());
    BigDecimal threeHalves = halfMin.multiply(new BigDecimal(3));
    decimal("decimal-three-halves-subnormal", "1.5 subnormals exactly: a tie that goes up to the even 2",
        threeHalves.unscaledValue().toString(), threeHalves.scale());
    decimal("decimal-huge-scale", "1 with scale 2147483647 is zero, without building the number",
        "1", Integer.MAX_VALUE);
    decimal("decimal-minus-huge-scale", "-1 with scale 2147483647 is negative zero", "-1", Integer.MAX_VALUE);
    for (int i = 0; i < 40; i++) {
      BigInteger unscaled = new BigInteger(1 + random.nextInt(126), random);
      if (random.nextBoolean()) {
        unscaled = unscaled.negate();
      }
      decimal("decimal-spread-" + i, "up to 38 digits at a spread of scales",
          unscaled.toString(), random.nextInt(77) - 38);
    }
  }

  // ------------------------------------------------------------------ text.json

  private void toText(String name, String note, String sketch) {
    add("text", name, "to_text", note, null, "sketch", sketch);
  }

  private void fromText(String name, String note, String error, String text) {
    add("text", name, "from_text", note, error, "text", text);
  }

  private void textCases() {
    toText("to-worked-example", "the 14 bytes of the worked example: one character of padding",
        sk(16, boxed(WORKED)));
    toText("to-empty", "the 3-byte empty sketch: no padding", sk(16));
    toText("to-empty-m128", "a 4-byte sketch: two characters of padding", sk(128));
    toText("to-empty-m16384", "a 5-byte sketch: one character of padding", sk(16384));
    toText("to-one-value", "a 6-byte sketch: no padding", sk(16, 1.0));
    toText("to-plus-and-slash", "bytes whose text uses both + and /, never - or _",
        sk(16, rep(1.0, 0xFBFFL), rep(1.01, 0xFFFFL)));
    toText("to-spread", "a longer sketch stays on one line", sk(16, spread()));

    fromText("from-worked-example", "the worked example's text", null, "ASoQAQQABQB8AgcBKAA=");
    fromText("from-empty", "the empty sketch", null, "AQAQ");
    fromText("from-spaces", "spaces between and around groups are ignored", null,
        " ASoQ AQQA BQB8 AgcB KAA= ");
    fromText("from-line-breaks", "line feeds and carriage returns are ignored anywhere", null,
        "ASoQAQQ\nABQB8Ag\r\ncBKAA=\n");
    fromText("from-space-inside-padding", "a space between the padding characters is ignored too", null,
        "AQQQAQADAQ= =");
    fromText("from-non-canonical-bytes", "the bytes may be non-canonical, as with decode: a wide block",
        null, "AQQQAQADAQ==");
    fromText("error-missing-padding", "padding is required", "text", "ASoQAQQABQB8AgcBKAA");
    fromText("error-one-padding-short", "one = where two are needed", "text", "AQQQAQADAQ=");
    fromText("error-extra-padding", "three = where one is needed", "text", "ASoQAQQABQB8AgcBKAA===");
    fromText("error-padding-only-group", "a group of four = after complete bytes", "text", "AQAQ====");
    fromText("error-padding-in-middle", "= before the end", "text", "AQ==AQAQ");
    fromText("error-unused-bits", "the last character carries bits that belong to no byte", "text",
        "ASoQAQQABQB8AgcBKAB=");
    fromText("error-unused-bits-two-padding", "the same with two = of padding", "text", "AQQQAQADAR==");
    fromText("error-url-alphabet", "- and _ belong to the URL alphabet, not this one", "text", "AQ-_");
    fromText("error-tab", "a tab is not a space or a line break", "text", "AQAQ\t");
    fromText("error-other-character", "any character outside the alphabet", "text", "AQA*");
    fromText("error-non-ascii", "a non-ASCII letter", "text", "éQAQ");
    fromText("error-length", "five characters cannot be Base64", "text", "AQAQA");
    fromText("error-empty", "no characters decode to no bytes, which end early", "truncated", "");
    fromText("error-only-spaces", "the same after spaces are removed", "truncated", " \n ");
    fromText("error-version", "good Base64 of bytes with version 2", "version", "AgAQ");
    fromText("error-trailing-byte", "good Base64 of a sketch followed by one more byte", "trailing_bytes",
        "AQAQAA==");
  }

  // ------------------------------------------------------------------ math.json

  private void log(String name, String note, double x) {
    add("math", "log-" + name, "log", note, null, "x", d(x));
  }

  private void exp(String name, String note, double x) {
    add("math", "exp-" + name, "exp", note, null, "x", d(x));
  }

  private void mathCases() {
    log("one", "log(1) is exactly 0", 1.0);
    log("one-next-up", "one ulp above 1", Math.nextUp(1.0));
    log("one-next-down", "one ulp below 1", Math.nextDown(1.0));
    log("two", "log(2)", 2.0);
    log("half", "log(0.5)", 0.5);
    log("ten", "log(10)", 10.0);
    log("e", "the double nearest e", Math.E);
    log("largest", "the largest finite double", Double.MAX_VALUE);
    log("smallest-normal", "the smallest normal double", Double.MIN_NORMAL);
    log("largest-subnormal", "the largest subnormal double: fdlibm rescales it first",
        Math.nextDown(Double.MIN_NORMAL));
    log("smallest-subnormal", "the smallest subnormal double", Double.MIN_VALUE);
    log("sqrt-half", "the double nearest sqrt(1/2), near where fdlibm changes the exponent it splits off",
        0x1.6a09e667f3bcdp-1);
    log("sqrt-half-next-up", "one ulp above it", Math.nextUp(0x1.6a09e667f3bcdp-1));
    log("sqrt-two", "the double nearest sqrt(2)", 0x1.6a09e667f3bcdp0);
    log("sqrt-two-next-down", "one ulp below it", Math.nextDown(0x1.6a09e667f3bcdp0));
    log("near-one-small-f-above", "1 + 2^-21: inside fdlibm's branch for |f| below 2^-20", 1.0 + 0x1.0p-21);
    log("near-one-small-f-below", "1 - 2^-21", 1.0 - 0x1.0p-21);
    log("near-one-2-pow-minus-19", "1 + 2^-19: just outside that branch", 1.0 + 0x1.0p-19);
    for (int m : LADDER) {
      double g = gamma(m);
      log("gamma-m" + m, "gamma at m = " + m, g);
      log("gamma-m" + m + "-next-up", "one ulp above it", Math.nextUp(g));
      log("zero-threshold-m" + m + "-next-up", "the smallest value m = " + m + " puts in a bucket",
          Math.nextUp(zeroThreshold(m)));
    }
    Random random = new Random(1908_10693L);
    for (int i = 0; i < 160; i++) {
      // Any positive normal double: a random exponent and a random mantissa.
      long bits = ((long) (1 + random.nextInt(2046)) << 52) | (random.nextLong() >>> 12);
      log("spread-" + i, "a positive normal double", Double.longBitsToDouble(bits));
    }
    for (int i = 0; i < 40; i++) {
      double x = 1.0 + (random.nextDouble() - 0.5) * 0x1.0p-4;
      log("near-one-" + i, "within 3% of 1, where the result loses the most digits", x);
    }

    exp("zero", "exp(0) is exactly 1", 0.0);
    exp("negative-zero", "exp(-0) is exactly 1", -0.0);
    exp("one", "exp(1)", 1.0);
    exp("minus-one", "exp(-1)", -1.0);
    exp("tiny", "2^-29: below fdlibm's threshold of 2^-28, the result is 1 + x", 0x1.0p-29);
    exp("tiny-threshold", "2^-28 itself", 0x1.0p-28);
    exp("half-ln2", "the double nearest ln(2) / 2, where argument reduction starts", 0x1.62e42fefa39efp-2);
    exp("half-ln2-next-up", "one ulp above it", Math.nextUp(0x1.62e42fefa39efp-2));
    exp("three-halves-ln2", "the double nearest 1.5 ln(2), where reduction changes method",
        0x1.0a2b23f3bab73p0);
    exp("three-halves-ln2-next-up", "one ulp above it", Math.nextUp(0x1.0a2b23f3bab73p0));
    exp("largest-finite", "about 709.78: the result is just below the largest finite double", 0x1.62e42fefa39efp9);
    exp("smallest-normal-result", "about -708.4: the result is near the smallest normal double", -0x1.6232bdd7abcd2p9);
    exp("subnormal-result", "-740: the result is subnormal", -740.0);
    exp("smallest-nonzero-result", "about -745.13: the result is the smallest subnormal double", -0x1.74910d52d3051p9);
    for (int m : LADDER) {
      double s = scale(m);
      exp("gamma-m" + m, "1 / s at m = " + m + ": gives gamma", 1.0 / s);
      long hi = index(m, Double.MAX_VALUE);
      long lo = index(m, Double.MIN_NORMAL);
      exp("top-index-m" + m, "hi / s at m = " + m + ": the highest bucket", hi / s);
      exp("bottom-index-m" + m, "lo / s at m = " + m + ": the lowest bucket", lo / s);
    }
    for (int i = 0; i < 160; i++) {
      int m = LADDER[random.nextInt(LADDER.length)];
      long hi = index(m, Double.MAX_VALUE);
      long lo = index(m, Double.MIN_NORMAL);
      long k = lo + (long) (random.nextDouble() * (hi - lo));
      exp("spread-" + i, "i / s for bucket " + k + " at m = " + m, k / scale(m));
    }
    erfcCases(random);
  }

  // ------------------------------------------------------------------ erfc in math.json

  private void erfc(String name, String note, double x) {
    add("math", "erfc-" + name, "erfc", note, null, "x", d(x));
  }

  private void erfcCases(Random random) {
    erfc("zero", "erfc(0) is exactly 1", 0.0);
    erfc("smallest-subnormal", "below 2^-56 the result is 1 - x", Double.MIN_VALUE);
    erfc("2-pow-minus-57", "2^-57: still 1 - x", 0x1.0p-57);
    erfc("2-pow-minus-56", "2^-56: the first argument past that branch", 0x1.0p-56);
    erfc("quarter-next-down", "one ulp below 1/4, where the small-argument form changes",
        Math.nextDown(0.25));
    erfc("quarter", "1/4", 0.25);
    erfc("0.84375-next-down", "one ulp below 0.84375, the end of the first interval",
        Math.nextDown(0.84375));
    erfc("0.84375", "0.84375", 0.84375);
    erfc("one", "erfc(1)", 1.0);
    erfc("1.25-next-down", "one ulp below 1.25, the end of the second interval", Math.nextDown(1.25));
    erfc("1.25", "1.25", 1.25);
    double third = Double.longBitsToDouble(0x4006DB6D00000000L);
    erfc("1-over-0.35-next-down", "one ulp below the high-word boundary near 1/0.35",
        Math.nextDown(third));
    erfc("1-over-0.35", "the high-word boundary 0x4006DB6D near 1/0.35, about 2.857", third);
    erfc("six", "6", 6.0);
    erfc("27", "27: the result is subnormal", 27.0);
    erfc("28-next-down", "one ulp below 28: the last argument with a result above 0",
        Math.nextDown(28.0));
    erfc("28", "28 and above give exactly 0", 28.0);
    erfc("1e300", "a huge argument gives 0", 1e300);
    erfc("largest", "the largest finite double gives 0", Double.MAX_VALUE);
    erfc("z-1.96", "sqrt(1.96^2 / 2): a p-value of about 0.05", Math.sqrt(1.96 * 1.96 / 2.0));
    erfc("low-word-all-ones", "an argument whose low word is all ones, which the method clears",
        Double.longBitsToDouble(0x40100000FFFFFFFFL));
    for (int i = 0; i < 60; i++) {
      erfc("first-" + i, "below 0.84375", random.nextDouble() * 0.84375);
    }
    for (int i = 0; i < 40; i++) {
      erfc("second-" + i, "from 0.84375 to 1.25", 0.84375 + random.nextDouble() * (1.25 - 0.84375));
    }
    for (int i = 0; i < 60; i++) {
      erfc("third-" + i, "from 1.25 to 1/0.35", 1.25 + random.nextDouble() * (1 / 0.35 - 1.25));
    }
    for (int i = 0; i < 80; i++) {
      erfc("fourth-" + i, "from 1/0.35 to 28", 1 / 0.35 + random.nextDouble() * (28 - 1 / 0.35));
    }
    for (int i = 0; i < 40; i++) {
      erfc("tiny-" + i, "a small argument, 2^-70 to 2^-2",
          Math.scalb(1.0 + random.nextDouble(), -70 + random.nextInt(68)));
    }
  }

  // ------------------------------------------------------------------ random sketches

  /** A sketch of random values of both signs, with zeros, repeats and large counts. */
  private static String randomSketch(Random random, int m, int buckets, boolean oneSign) {
    List<Object> vs = new ArrayList<>();
    for (int i = 0; i < buckets; i++) {
      int kind = random.nextInt(12);
      double v;
      if (kind == 0 && !oneSign) {
        v = 0.0;
      } else {
        v = Math.exp(random.nextGaussian() * (kind < 3 ? 40.0 : 2.0));
        if (!oneSign && kind % 3 == 1) {
          v = -v;
        }
      }
      long times = kind < 2 ? 1 + (random.nextLong() >>> (12 + random.nextInt(46))) : 1 + random.nextInt(9);
      vs.add(rep(v, times));
    }
    return sk(m, vs.toArray());
  }

  // ------------------------------------------------------------------ bounds.json

  private void rankBounds(String name, String note, String error, String sketch, double... xs) {
    List<Object> values = new ArrayList<>();
    for (double x : xs) {
      values.add(d(x));
    }
    add("bounds", "rank-" + name, "rank_bounds", note, error, "sketch", sketch, "values", values);
  }

  private void countBetween(String name, String note, String error, String sketch, double... lowHigh) {
    List<Object> ranges = new ArrayList<>();
    for (int i = 0; i < lowHigh.length; i += 2) {
      Map<String, Object> range = new LinkedHashMap<>();
      range.put("low", d(lowHigh[i]));
      range.put("high", d(lowHigh[i + 1]));
      ranges.add(range);
    }
    add("bounds", "count-" + name, "count_between_bounds", note, error, "sketch", sketch, "ranges", ranges);
  }

  private void quantileBounds(String name, String note, String error, String sketch, double... qs) {
    List<Object> quantiles = new ArrayList<>();
    for (double q : qs) {
      quantiles.add(d(q));
    }
    add("bounds", "quantile-" + name, "quantile_with_bounds", note, error,
        "sketch", sketch, "quantiles", quantiles);
  }

  private void boundsCases() {
    final double inf = Double.POSITIVE_INFINITY;
    final double[] usual = {0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0};
    String worked = sk(16, boxed(WORKED));
    String thirds = sk(16, -5.0, 0.0, 7.0);
    String small = sk(16, -3.0, -3.0, 0.0, 1.0, 2.0, 2.0, 3.0);
    double t = zeroThreshold(16);

    rankBounds("spec-worked-example",
        "the worked example: -1.5, 0, 1.0 x3, 1.01, 1.03 x2, 1.05, 2.0. The rank of 1.0 is from 2/10 to 6/10, "
            + "because 1.0 and 1.01 share bucket 0",
        null, worked, -inf, -2.0, -1.5, -1.0, 0.0, 0.5, 1.0, 1.01, 1.02, 1.03, 1.05, 1.5, 2.0, 100.0, inf);
    rankBounds("empty", "an empty sketch has no rank: NULL for every value, the infinities included",
        null, sk(16), 1.0, 0.0, -inf, inf);
    rankBounds("nan", "a NaN value is an error", "invalid_value", sk(16, 1.0), Double.NaN);
    rankBounds("empty-nan", "a NaN value is an error even on an empty sketch", "invalid_value",
        sk(16), Double.NaN);
    rankBounds("rounds-outward",
        "three values: 1/3 rounds down as a lower bound and up as an upper bound, and so does 2/3",
        null, thirds, -5.0, 0.0, 7.0, -6.0, 1.0);
    rankBounds("no-bucket-at-value", "a value whose bucket is empty has equal bounds", null,
        small, -10.0, -2.0, 0.5, 1.5, 2.5, 10.0);
    rankBounds("zero-threshold",
        "at m=16 the zero count takes |x| up to t; one ulp further is the lowest bucket, which is empty here",
        null, small, t, Math.nextUp(t), -t, -Math.nextUp(t), Double.MIN_VALUE, -Double.MIN_VALUE, -0.0);
    rankBounds("bucket-edges", "the first double of buckets 1 and 2 at m=16, and the double below each",
        null, sk(16, 1.0, flip(16, 1), flip(16, 2)),
        Math.nextDown(flip(16, 1)), flip(16, 1), Math.nextDown(flip(16, 2)), flip(16, 2));
    rankBounds("largest-doubles", "the largest finite doubles of both signs sit in the outermost buckets",
        null, sk(16, spread()), Double.MAX_VALUE, -Double.MAX_VALUE, 1e308, -1e308, Double.MIN_NORMAL);
    rankBounds("total-2-pow-63-minus-1", "the largest total: the quotients need more than 64 bits to round",
        null, largestTotal(127), -1.0, 0.0, 1.0, 2.0, 0x1.0p63, 0x1.0p126, 0x1.0p127, inf);
    rankBounds("large-counts", "counts of 2^40 and 3 x 2^40", null,
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)), 0.5, 1.0, 1.5, 2.0, 3.0);
    for (int m : LADDER) {
      rankBounds("spread-m" + m, "the fixed spread at m = " + m, null, sk(m, spread()),
          -1e300, -3.5, -0.5, 0.0, 1e-300, 0.001, 1.0, 2.0, 10.0, 123456.789, 1e300);
    }
    rankBounds("off-ladder-m21", "the fixed spread at m = 21", null, sk(21, spread()), -3.5, 0.0, 1.0, 10.0);

    countBetween("small", "-3 x2, 0, 1, 2 x2, 3: counts of low < v <= high as certain ranges", null, small,
        1.0, 3.0, 1.5, 2.5, -3.0, 0.5, 0.0, inf, -inf, 0.0, -inf, -3.0, -inf, inf, 10.0, 20.0, -10.0, -5.0);
    countBetween("low-equals-high", "equal thresholds give 0 and 0, also for -0 and 0 and for an infinity",
        null, small, 2.0, 2.0, -0.0, 0.0, 0.0, -0.0, inf, inf, -inf, -inf);
    countBetween("same-bucket", "different thresholds in one bucket give 0 and that bucket's count", null,
        small, 2.0, Math.nextUp(2.0), -0.0, Double.MIN_VALUE, -Double.MIN_VALUE, Double.MIN_VALUE,
        Math.nextDown(-3.0), -3.0, 5.0, Math.nextUp(5.0));
    countBetween("adjacent-buckets", "thresholds in neighbouring buckets: nothing is certain between them",
        null, sk(16, 1.0, flip(16, 1), flip(16, 1), flip(16, 2)), 1.0, flip(16, 1), flip(16, 1), flip(16, 2));
    countBetween("negative-to-positive", "a range across the zero count", null, worked,
        -1.5, 1.0, -2.0, 2.0, -1.0, 1.04, -1.5, 0.0, 0.0, 2.0);
    countBetween("empty", "an empty sketch gives 0 and 0", null, sk(16), 1.0, 2.0, -inf, inf, 3.0, 3.0);
    countBetween("nan-low", "a NaN threshold is an error", "invalid_value", small, Double.NaN, 1.0);
    countBetween("nan-high", "a NaN threshold is an error", "invalid_value", small, 1.0, Double.NaN);
    countBetween("empty-nan", "a NaN threshold is an error even on an empty sketch", "invalid_value",
        sk(16), Double.NaN, Double.NaN);
    countBetween("low-above-high", "low above high is an error", "invalid_range", small, 2.0, 1.0);
    countBetween("low-above-high-infinite", "+Infinity above -Infinity is an error", "invalid_range",
        small, inf, -inf);
    countBetween("empty-low-above-high", "low above high is an error even on an empty sketch",
        "invalid_range", sk(16), 1.0, 0.0);
    countBetween("total-2-pow-63-minus-1", "the largest total: the counts are exact 64-bit whole numbers",
        null, largestTotal(127), -inf, inf, 0.0, inf, 1.0, 0x1.0p126, -1.0, 1.0, 0x1.0p63, inf);
    for (int m : new int[] {1, 16, 21, 32768}) {
      countBetween("spread-m" + m, "the fixed spread at m = " + m, null, sk(m, spread()),
          -inf, 0.0, -3.5, 1.0, 0.0, 1.0, 1.0, 2.0, 0.001, 123456.789, 1e-300, 1e300, -1e308, 1e308);
    }

    quantileBounds("spec-worked-example",
        "the worked example: each quantile with its bucket's value bounds and rank bounds", null,
        worked, 0.0, 0.25, 0.5, 0.9, 1.0);
    quantileBounds("empty", "no values: NULL for every quantile", null, sk(16), 0.0, 0.5, 1.0);
    quantileBounds("q-nan", "q = NaN", "invalid_quantile", sk(16, 1.0), Double.NaN);
    quantileBounds("q-above-1", "q = 1 + one ulp", "invalid_quantile", sk(16, 1.0), Math.nextUp(1.0));
    quantileBounds("empty-q-negative", "an invalid q is an error even on an empty sketch",
        "invalid_quantile", sk(16), -0.5);
    quantileBounds("zero-count", "the zero count's value bounds are -t and t", null,
        sk(16, 0.0, 0.0, 5.0, -5.0), 0.0, 0.4, 0.6, 1.0);
    quantileBounds("negative-bucket", "a negative bucket's bounds are the positive bucket's, negated and swapped",
        null, sk(16, -2.0, 2.0), 0.0, 1.0);
    quantileBounds("total-above-2-pow-53-last-bucket",
        "at q = 1 no running total exceeds the rank and the walk falls back to its last bucket, "
            + "whose rank bounds end at exactly 1",
        null, sk(16, rep(1.0, (1L << 54) + 2), 1000.0), 0.0, 0.5, 1.0);
    quantileBounds("total-above-2-pow-53-zero-last", "the same fallback when the zero count is last",
        null, sk(16, rep(-1.0, (1L << 54) + 2), 0.0), 1.0);
    quantileBounds("total-above-2-pow-53-negative-last", "the same fallback inside the negative store",
        null, sk(16, rep(-1000.0, (1L << 54) + 2), -1.0), 1.0);
    quantileBounds("total-2-pow-63-minus-1", "the largest total", null, largestTotal(127), usual);
    for (int m : LADDER) {
      quantileBounds("extremes-m" + m,
          "the outermost buckets at m = " + m + ": the upper bound of the top bucket is the largest finite "
              + "double, and the lowest bucket starts just above t",
          null, sk(m, Double.MAX_VALUE, -Double.MAX_VALUE, Math.nextUp(zeroThreshold(m)),
              -Math.nextUp(zeroThreshold(m)), 0.0),
          0.0, 0.25, 0.5, 0.75, 1.0);
      quantileBounds("spread-m" + m, "the fixed spread at m = " + m, null, sk(m, spread()), usual);
    }
    quantileBounds("off-ladder-m21", "the fixed spread at m = 21", null, sk(21, spread()), usual);
    Random random = new Random(2026_12_08L);
    for (int i = 0; i < 12; i++) {
      int m = i < 6 ? LADDER[random.nextInt(LADDER.length)] : 1 + random.nextInt(300);
      String sketch = randomSketch(random, m, 5 + random.nextInt(40), false);
      quantileBounds("random-" + i, "a random sketch at m = " + m, null, sketch, usual);
      rankBounds("random-" + i, "a random sketch at m = " + m, null, sketch,
          -1e10, -1.0, -0.1, 0.0, 0.1, 1.0, 7.5, 1e10);
      countBetween("random-" + i, "a random sketch at m = " + m, null, sketch,
          -inf, inf, -1.0, 1.0, 0.0, 10.0, -1e10, -0.5, 0.5, 0.6);
    }
  }

  // ------------------------------------------------------------------ sum.json

  /** Adds the four sum and mean cases for one sketch. */
  private void sums(String name, String note, String sumError, String boundsError, String sketch) {
    add("sum", "sum-" + name, "sum", note, sumError, "sketch", sketch);
    add("sum", "mean-" + name, "mean", note, null, "sketch", sketch);
    add("sum", "sum-with-bounds-" + name, "sum_with_bounds", note, boundsError, "sketch", sketch);
    add("sum", "mean-with-bounds-" + name, "mean_with_bounds", note, null, "sketch", sketch);
  }

  private void sumCases() {
    sums("spec-worked-example", "the worked example: true sum 7.62, mean 0.762", null, null,
        sk(16, boxed(WORKED)));
    sums("empty", "no values: NULL", null, null, sk(16));
    sums("one-value", "a single 1.0: the estimate is c, about 1.01, alpha above the truth", null, null,
        sk(16, 1.0));
    sums("column-of-ones", "1,000 values of 1.0 at m=16 sum about 1% high: the bound is reached", null, null,
        sk(16, rep(1.0, 1000)));
    sums("only-zeros", "only zeros: the estimate is +0.0 and the bounds are -3t and 3t", null, null,
        sk(16, 0.0, 0.0, 0.0));
    sums("cancels-exactly", "5 and -5: the exact sum is zero, returned as +0.0, inside bounds of both signs",
        null, null, sk(16, 5.0, -5.0));
    sums("only-negative", "values of one negative sign", null, null, sk(16, -1.0, -2.5, -1000.0));
    sums("mixed-signs", "positives and negatives that nearly cancel: wide bounds", null, null,
        sk(16, 1000.0, -999.0, 3.0, -4.0, 0.0));
    sums("one-third-mean", "three values of 1.0: the mean is the sum over 3, rounded once", null, null,
        sk(16, 1.0, 1.0, 2.0));
    sums("far-apart-magnitudes", "1e300 and 1e-300: the small value is lost only in the final rounding",
        null, null, sk(16, 1e300, 1e-300, -1e-300, 1e-300));
    sums("smallest-buckets", "values just above t: the sum is exact in units of 2^-1074", null, null,
        sk(16, Math.nextUp(zeroThreshold(16)), Math.nextUp(zeroThreshold(16)), -Math.nextUp(zeroThreshold(16)),
            Double.MIN_NORMAL * 3));
    sums("largest-value-once", "one largest finite double: every result fits", null, null,
        sk(16, Double.MAX_VALUE));
    sums("too-large", "three of the largest finite double: the sum is an error, the mean is not",
        "sum_too_large", "sum_too_large", sk(16, rep(Double.MAX_VALUE, 3)));
    sums("too-large-negative", "the same, negative", "sum_too_large", "sum_too_large",
        sk(16, rep(-Double.MAX_VALUE, 3)));
    sums("huge-values-cancel", "the largest doubles of both signs cancel before any rounding, "
            + "in the estimate and in both bounds",
        null, null, sk(16, rep(Double.MAX_VALUE, 5), rep(-Double.MAX_VALUE, 5)));
    int found = 0;
    for (int m = 1; m <= 40 && found < 2; m++) {
      String sketch = sk(m, rep(Double.MAX_VALUE / 2, 2));
      Map<String, Object> probe = new LinkedHashMap<>();
      probe.put("id", "(probe)");
      probe.put("op", "sum");
      probe.put("sketch", sketch);
      Map<String, Object> bounds = new LinkedHashMap<>(probe);
      bounds.put("op", "sum_with_bounds");
      if (ConformanceRunner.evaluate(probe).get("error") == null
          && ConformanceRunner.evaluate(bounds).get("error") != null) {
        found++;
        sums("bound-too-large-m" + m,
            "two values of half the largest double at m = " + m + ": the sum fits, its upper bound does not",
            null, "sum_too_large", sketch);
      }
    }
    if (found == 0) {
      throw new AssertionError("no sketch whose sum fits while its upper bound does not");
    }
    sums("total-2-pow-63-minus-1", "the largest total: counts of 2^56 - 1 times values up to 2^127", null, null,
        largestTotal(127));
    sums("large-counts", "counts of 2^40 and 3 x 2^40", null, null,
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)));
    for (int m : LADDER) {
      sums("moderate-m" + m, "values of both signs at m = " + m, null, null,
          sk(m, 1.0, 2.0, 10.0, 0.001, -3.5, 0.0, 123456.789, -0.5, 1.0, 1.0, 1e-300, -1e15));
    }
    sums("off-ladder-m21", "the same values at m = 21", null, null,
        sk(21, 1.0, 2.0, 10.0, 0.001, -3.5, 0.0, 123456.789, -0.5, 1.0, 1.0, 1e-300, -1e15));
    Random random = new Random(1_618_033L);
    for (int i = 0; i < 40; i++) {
      int m = i % 2 == 0 ? LADDER[random.nextInt(LADDER.length)] : 1 + random.nextInt(300);
      boolean oneSign = i % 4 == 3;
      sums("random-" + i, "a random sketch at m = " + m + (oneSign ? ", positive values only" : ""),
          null, null, randomSketch(random, m, 3 + random.nextInt(60), oneSign));
    }
  }

  // ------------------------------------------------------------------ subtract.json

  private void subtract(String name, String note, String error, String a, String b) {
    add("subtract", name, "subtract", note, error, "a", a, "b", b);
  }

  /** The merge of two sketches, for use as a subtraction's input. */
  private static String merged(String a, String b) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("id", "(input)");
    c.put("op", "merge");
    c.put("a", a);
    c.put("b", b);
    return (String) ConformanceRunner.evaluate(c).get("sketch");
  }

  private void subtractCases() {
    String worked = sk(16, boxed(WORKED));
    String other = sk(16, 2.0, 3.0, 0.0, 0.0, -7.0, 1.0);

    subtract("undoes-merge", "the worked example merged with six more values, minus those six, "
        + "is the worked example", null, merged(worked, other), other);
    subtract("undoes-merge-other-side", "the same merge minus the worked example", null,
        merged(worked, other), worked);
    subtract("from-itself", "a sketch minus itself is an empty sketch with its factor, not NULL", null,
        worked, worked);
    subtract("empty-from-full", "subtracting an empty sketch changes nothing", null, worked, sk(16));
    subtract("empty-from-empty", "two empty sketches", null, sk(16), sk(16));
    subtract("bucket-reaches-zero", "buckets that reach 0 are dropped: a dense store becomes sparse", null,
        sk(16, flip(16, 1), flip(16, 2), flip(16, 3), flip(16, 4), flip(16, 5), flip(16, 60)),
        sk(16, flip(16, 2), flip(16, 3), flip(16, 4)));
    subtract("partial-counts", "counts go down without reaching 0", null,
        sk(16, rep(1.0, 10), rep(2.0, 7), rep(0.0, 4), rep(-3.0, 5)),
        sk(16, rep(1.0, 3), rep(2.0, 6), rep(0.0, 1), rep(-3.0, 4)));
    subtract("only-zero-count", "only zero counts", null, sk(16, rep(0.0, 7)), sk(16, rep(0.0, 3)));
    subtract("only-negative-store", "only the negative store changes", null,
        sk(16, 1.0, -1.0, -2.0, -2.0), sk(16, -2.0));
    subtract("large-counts", "counts near 2^56", null,
        sk(16, rep(1.0, MAX_COUNT), rep(2.0, MAX_COUNT)), sk(16, rep(1.0, MAX_COUNT - 1), rep(2.0, 1)));
    subtract("largest-total", "the largest total minus its zero count", null,
        largestTotal(127), sk(16, rep(0.0, 127)));

    // Folding.
    subtract("fold-b-32-from-16", "b at m=32 is folded to m=16 before its counts come out", null,
        merged(worked, sk(32, boxed(WORKED))), sk(32, boxed(WORKED)));
    subtract("fold-a-64-minus-16", "a at m=64 is folded to m=16: the result has the coarser factor", null,
        sk(64, 1.0, 1.01, 1.02, 1.03, 2.0, 0.5, -0.5), sk(16, 1.0, 0.5));
    subtract("fold-a-empty-b", "an empty coarser b still drags the result down to its factor", null,
        sk(64, 1.0, 1.01, 1.02, 1.03, 2.0, 0.5, -0.5), sk(4));
    subtract("fold-empty-a", "an empty a at m=32 minus an empty b at m=16 is empty at m=16", null,
        sk(32), sk(16));
    subtract("fold-negative-indexes", "values below 1 fold with floor(j / 2), toward minus infinity", null,
        merged(sk(16, 0.5, 0.25), sk(32, flip(32, -1), flip(32, -2), flip(32, -3), flip(32, -4))),
        sk(32, flip(32, -1), flip(32, -2), flip(32, -3), flip(32, -4)));
    subtract("fold-k7-off-ladder", "m=21 folds into m=3 with k = 7", null,
        merged(sk(3, 1.0), sk(21, spread())), sk(21, spread()));
    subtract("fold-32768-from-1", "the finest level comes out of the coarsest, k = 32768", null,
        merged(sk(1, spread()), sk(32768, spread())), sk(32768, spread()));

    // Errors.
    subtract("error-count-too-small", "b has three in a bucket where a has two", "negative_count",
        sk(16, 1.0, 1.0, 2.0), sk(16, 1.0, 1.0, 1.0));
    subtract("error-bucket-absent", "b has a bucket a does not have", "negative_count",
        sk(16, 1.0, 2.0), sk(16, 3.0));
    subtract("error-zero-count", "b has more zeros than a", "negative_count",
        sk(16, 0.0, 1.0), sk(16, 0.0, 0.0));
    subtract("error-negative-store", "b has a negative value a does not have", "negative_count",
        sk(16, 1.0, 2.0), sk(16, -1.0));
    subtract("error-from-empty", "anything from an empty sketch", "negative_count", sk(16), sk(16, 1.0));
    subtract("error-after-fold", "a at m=64 has the buckets of b at m=64, but not after b is built at m=16 "
        + "from a different value in the folded bucket's neighbour", "negative_count",
        sk(64, 1.0, 2.0), sk(16, 1.0, 1.1));
    subtract("error-fold-count-limit", "a at m=2 has 2^55 in each of two buckets that fold into one at m=1: "
        + "the fold follows the merge rule and fails", "count_limit",
        sk(2, rep(1.0, 1L << 55), rep(1.2, 1L << 55)), sk(1, 1.0));
    subtract("error-fold-count-limit-first", "the fold is checked before the counts: the same a, minus a b "
        + "it does not contain", "count_limit",
        sk(2, rep(1.0, 1L << 55), rep(1.2, 1L << 55)), sk(1, 0.0, 50.0));
    subtract("error-fold-count-limit-b", "b is the one whose fold fails", "count_limit",
        sk(1, 1.0), sk(2, rep(1.0, 1L << 55), rep(1.2, 1L << 55)));
    subtract("error-factors-16-and-24", "neither factor divides the other", "incompatible_factors",
        sk(16, 1.0, 1.5), sk(24, 1.0));
    subtract("error-factors-empty", "two empty sketches still cannot be subtracted across 16 and 24",
        "incompatible_factors", sk(16), sk(24));

    Random random = new Random(27_182_818L);
    for (int i = 0; i < 16; i++) {
      int[] ms = i % 4 == 0 ? new int[] {16, 16} : i % 4 == 1 ? new int[] {64, 8} : i % 4 == 2
          ? new int[] {4, 128} : new int[] {21, 3};
      String a = randomSketch(random, ms[0], 3 + random.nextInt(40), false);
      String b = randomSketch(random, ms[1], 3 + random.nextInt(40), false);
      subtract("random-" + i, "a random merge at m = " + ms[0] + " and " + ms[1] + ", minus its second part",
          null, merged(a, b), b);
    }
  }

  // ------------------------------------------------------------------ tests.json

  private void mannWhitney(String name, String note, String error, String a, String b) {
    add("tests", "mann-whitney-" + name, "mann_whitney", note, error, "a", a, "b", b);
  }

  private void thresholdTest(String name, String note, String error, String a, String b, double threshold) {
    add("tests", "threshold-" + name, "threshold_test", note, error, "a", a, "b", b,
        "threshold", d(threshold));
  }

  private void testCases() {
    final double inf = Double.POSITIVE_INFINITY;
    String low = sk(16, 1.0, 2.0, 3.0);
    String high = sk(16, 4.0, 5.0, 6.0);

    mannWhitney("complete-separation", "A = 1, 2, 3 against B = 4, 5, 6: no A value is larger, "
        + "z^2 = 27/7 and p is about 0.0495", null, low, high);
    mannWhitney("complete-separation-swapped", "the same swapped: probability 1, the same p", null, high, low);
    mannWhitney("ties", "A = 1, 2, 2 against B = 2, 3: two tied pairs of six, so the probability is "
        + "1/6 between 0 and 2/6", null, sk(16, 1.0, 2.0, 2.0), sk(16, 2.0, 3.0));
    mannWhitney("one-bucket", "every value of both sketches in one bucket: probability 0.5 between 0 and 1, "
        + "and no p-value", null, sk(16, 5.0, 5.0), sk(16, 5.0, 5.0, 5.0));
    mannWhitney("only-zeros", "the zero count is one position on the walk: no p-value", null,
        sk(16, 0.0), sk(16, 0.0, 0.0));
    mannWhitney("identical", "a sketch against itself: probability 0.5 and p exactly 1", null,
        sk(16, boxed(WORKED)), sk(16, boxed(WORKED)));
    mannWhitney("one-value-each", "one value each, in different buckets", null, sk(16, 1.0), sk(16, 2.0));
    mannWhitney("signs-and-zero", "negatives, zeros and positives are ordered as the quantile walk orders them",
        null, sk(16, -10.0, -1.0, 0.0, 1.0, 10.0, 10.0), sk(16, -100.0, -1.0, 0.0, 0.0, 5.0));
    mannWhitney("empty-a", "an empty A: NULL", null, sk(16), low);
    mannWhitney("empty-b", "an empty B: NULL", null, low, sk(16));
    mannWhitney("empty-both", "both empty: NULL", null, sk(16), sk(16));
    mannWhitney("empty-across-factors", "an empty sketch at another factor that divides: NULL", null,
        sk(4), low);
    mannWhitney("error-factors-16-and-24", "neither factor divides the other", "incompatible_factors",
        low, sk(24, 1.0));
    mannWhitney("error-factors-empty", "the factors are checked before emptiness", "incompatible_factors",
        sk(16), sk(24));
    mannWhitney("fold-64-against-4", "A at m=64 is folded to m=4 first: values that were apart now tie", null,
        sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0), sk(4, 1.0, 1.15, 2.5, 2.5));
    mannWhitney("fold-4-against-64", "the same with B the finer sketch", null,
        sk(4, 1.0, 1.15, 2.5, 2.5), sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0));
    mannWhitney("large-counts", "counts of 2^40: the products need more than 128 bits", null,
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)), sk(16, rep(1.0, 3L << 40), rep(2.0, 1L << 40)));
    mannWhitney("largest-totals", "two sketches of 2^63 - 128 values, one a bucket higher: p underflows to 0",
        null, largestTotal(0), shiftedLargestTotal());
    mannWhitney("tiny-difference-huge-n", "2^50 values each with a small shift in shares", null,
        sk(16, rep(1.0, (1L << 49) + 1000), rep(2.0, (1L << 49) - 1000)),
        sk(16, rep(1.0, 1L << 49), rep(2.0, 1L << 49)));

    String full = sk(2, rep(1.0, 1L << 55), rep(1.2, 1L << 55));
    mannWhitney("error-fold-count-limit", "A at m=2 has 2^55 in each of two buckets that fold into one at "
        + "m=1: the fold follows the merge rule and fails", "count_limit", full, sk(1, 1.0));
    mannWhitney("error-fold-count-limit-b", "the same with B the finer sketch", "count_limit", sk(1, 1.0), full);
    mannWhitney("empty-before-fold", "emptiness is checked before the fold: NULL, not an error", null,
        full, sk(1));

    String a = sk(16, rep(1.0, 70), rep(10.0, 30));
    String b = sk(16, rep(1.0, 110), rep(10.0, 90));
    thresholdTest("error-fold-count-limit", "A at m=2 has 2^55 in each of two buckets that fold into one at "
        + "m=1: the fold follows the merge rule and fails", "count_limit", full, sk(1, 1.0), 5.0);
    thresholdTest("error-nan-before-fold", "a NaN threshold is checked before the fold", "invalid_value",
        full, sk(1, 1.0), Double.NaN);
    thresholdTest("empty-before-fold", "emptiness is checked before the fold: NULL, not an error", null,
        full, sk(1), 5.0);
    thresholdTest("two-shares", "30 of 100 against 90 of 200 above 5: z^2 = 6.25, p about 0.0124", null,
        a, b, 5.0);
    thresholdTest("two-shares-swapped", "the same swapped: the shares swap, p is the same", null, b, a, 5.0);
    thresholdTest("threshold-in-a-bucket", "the split is at the top of the threshold's bucket: values in "
        + "10's own bucket are not above 10, so nothing is above and there is no p-value", null, a, b, 10.0);
    thresholdTest("all-above", "everything is above 0.5: shares of 1 and no p-value", null, a, b, 0.5);
    thresholdTest("minus-infinity", "-Infinity: everything is above", null, a, b, -inf);
    thresholdTest("plus-infinity", "+Infinity: nothing is above", null, a, b, inf);
    thresholdTest("equal-shares", "a sketch against itself: z is 0 and p is exactly 1", null, a, a, 5.0);
    thresholdTest("zero-threshold", "threshold 0: the zero count is not above, positives are", null,
        sk(16, -1.0, 0.0, 0.0, 1.0, 2.0), sk(16, -2.0, -1.0, 0.0, 3.0), 0.0);
    thresholdTest("negative-threshold", "threshold -1.5: its own negative bucket is not above", null,
        sk(16, -3.0, -1.5, -1.0, 0.0, 2.0), sk(16, -2.0, -1.5, -1.5, 4.0), -1.5);
    thresholdTest("thirds", "1 of 3 against 2 of 3: shares rounded to nearest", null,
        sk(16, 1.0, 1.0, 9.0), sk(16, 1.0, 9.0, 9.0), 2.0);
    thresholdTest("empty-a", "an empty A: NULL", null, sk(16), a, 5.0);
    thresholdTest("empty-b", "an empty B: NULL", null, a, sk(16), 5.0);
    thresholdTest("error-nan", "a NaN threshold is an error", "invalid_value", a, b, Double.NaN);
    thresholdTest("error-nan-empty", "a NaN threshold is an error even when a sketch is empty",
        "invalid_value", a, sk(16), Double.NaN);
    thresholdTest("error-factors-16-and-24", "neither factor divides the other", "incompatible_factors",
        a, sk(24, 1.0), 5.0);
    thresholdTest("error-factors-empty", "the factors are checked before emptiness", "incompatible_factors",
        sk(16), sk(24), 5.0);
    thresholdTest("fold-64-against-4", "the threshold 1.1 is placed with m=4, where it shares a bucket "
        + "with 1.2: the split is above both", null,
        sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0), sk(4, 1.0, 1.15, 2.5, 2.5), 1.1);
    thresholdTest("fold-4-against-64", "the same with B the finer sketch", null,
        sk(4, 1.0, 1.15, 2.5, 2.5), sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0), 1.1);
    thresholdTest("large-counts", "counts of 2^40", null,
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)), sk(16, rep(1.0, 3L << 40), rep(2.0, 1L << 40)), 1.5);
    thresholdTest("largest-totals", "two sketches of 2^63 - 128 values", null,
        largestTotal(0), shiftedLargestTotal(), 0x1.0p63);
    thresholdTest("tiny-difference-huge-n", "2^50 values each with a small shift in shares", null,
        sk(16, rep(1.0, (1L << 49) + 1000), rep(2.0, (1L << 49) - 1000)),
        sk(16, rep(1.0, 1L << 49), rep(2.0, 1L << 49)), 1.5);

    Random random = new Random(314_159_265L);
    for (int i = 0; i < 30; i++) {
      int[] ms = i % 3 == 0 ? new int[] {16, 16} : i % 3 == 1 ? new int[] {64, 8} : new int[] {3, 21};
      List<Object> va = new ArrayList<>();
      List<Object> vb = new ArrayList<>();
      int buckets = 2 + random.nextInt(30);
      double shift = random.nextGaussian() * (i % 5 == 0 ? 0.01 : 0.3);
      for (int j = 0; j < buckets; j++) {
        long times = i % 2 == 0 ? 1 + random.nextInt(20) : 1 + (random.nextLong() >>> (20 + random.nextInt(40)));
        double sign = random.nextInt(6) == 0 ? -1.0 : 1.0;
        va.add(rep(sign * Math.exp(random.nextGaussian() + shift), times));
        vb.add(rep(sign * Math.exp(random.nextGaussian()), 1 + times / 2 + random.nextInt(5)));
      }
      if (i % 4 == 0) {
        va.add(rep(0.0, 3));
        vb.add(rep(0.0, 2));
      }
      String sa = sk(ms[0], va.toArray());
      String sb = sk(ms[1], vb.toArray());
      mannWhitney("random-" + i, "random sketches at m = " + ms[0] + " and " + ms[1], null, sa, sb);
      thresholdTest("random-" + i, "random sketches at m = " + ms[0] + " and " + ms[1], null, sa, sb,
          i % 6 == 0 ? 0.0 : Math.exp(random.nextGaussian() * 0.7));
    }
  }

  /** {@link #largestTotal} with every bucket one power of two higher. */
  private static String shiftedLargestTotal() {
    List<Object> vs = new ArrayList<>();
    for (int i = 0; i < 128; i++) {
      vs.add(rep(Math.scalb(1.0, i + 1), MAX_COUNT));
    }
    return sk(16, vs.toArray());
  }
}
