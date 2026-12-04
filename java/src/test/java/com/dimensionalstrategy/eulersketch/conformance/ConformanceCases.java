package com.dimensionalstrategy.eulersketch.conformance;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The checked-in inputs of the conformance suite. {@link #files()} turns them into the case
 * files under {@code conformance/v1/}, with every expectation computed by the Java reference
 * through {@link ConformanceRunner#evaluate}, never typed by hand.
 *
 * <p>Cases are only ever added. Ids are stable: never rename or reuse one.
 */
final class ConformanceCases {
  private static final long MAX_COUNT = (1L << 56) - 1;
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

  private static String d(double v) {
    return ConformanceRunner.formatDouble(v);
  }

  private static Map<String, Object> rep(double v, long times) {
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
  private static String sk(int m, Object... vs) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("id", "(input)");
    c.put("op", "build");
    c.put("m", Integer.toString(m));
    c.put("values", values(vs));
    return (String) ConformanceRunner.evaluate(c).get("sketch");
  }

  /** Hand-assembled sketch bytes, for inputs no conforming writer produces. */
  private static final class Bytes {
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

  private static Bytes header(int flags, int m) {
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
  private static double flip(int m, int k) {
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

  private static final double[] WORKED = {1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5};

  private static Object[] boxed(double... vs) {
    Object[] out = new Object[vs.length];
    for (int i = 0; i < vs.length; i++) {
      out[i] = vs[i];
    }
    return out;
  }

  /** A fixed spread of values used at every accuracy level. */
  private static Object[] spread() {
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
  private static String largestTotal(long zeros) {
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
}
