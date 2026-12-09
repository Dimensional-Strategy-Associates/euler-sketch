package com.dimensionalstrategy.eulersketch.conformance;

import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.MAX_COUNT;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.WORKED;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.boxed;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.d;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.largestTotal;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.rep;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.sk;
import static com.dimensionalstrategy.eulersketch.conformance.ConformanceCases.spread;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The checked-in inputs of the engine suite. {@link #files()} turns them into the case files
 * under {@code conformance/v1/engine/}, with every expectation computed by the reference model
 * in {@link EngineRunner}, never typed by hand.
 *
 * <p>Cases are only ever added. Ids are stable: never rename or reuse one.
 */
final class EngineCases {
  private static final String AGG = "euler_sketch_agg";
  private static final String MERGE_AGG = "euler_sketch_merge_agg";

  /** Version byte 2: every reader rejects it. */
  private static final String MALFORMED = "02 00 10";
  /** One value in bucket 0 in a block wider than needed; the canonical form is 01 02 10 01 00 00. */
  private static final String NON_CANONICAL = "01 04 10 01 00 03 01";

  private final Map<String, List<Map<String, Object>>> files = new LinkedHashMap<>();

  private EngineCases() {}

  /** File name to file content, for every file of the engine suite. */
  static Map<String, String> files() {
    EngineCases c = new EngineCases();
    c.aggCases();
    c.mergeAggCases();
    c.scalarCases();
    c.percentileCases();
    c.addedScalarCases();
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, List<Map<String, Object>>> e : c.files.entrySet()) {
      Map<String, Object> envelope = new LinkedHashMap<>();
      envelope.put("suite", EngineRunner.SUITE);
      envelope.put("format", EngineRunner.FORMAT);
      envelope.put("sketch_version", EngineRunner.SKETCH_VERSION);
      envelope.put("cases", e.getValue());
      out.put(e.getKey() + ".json", Json.write(envelope));
    }
    return out;
  }

  // ------------------------------------------------------------------ helpers

  /** Marks "no accuracy_level argument", as opposed to a NULL one. */
  private static final Object DEFAULT_LEVEL = new Object();

  private static List<Object> list(Object... items) {
    return new ArrayList<>(Arrays.asList(items));
  }

  /** Doubles as the suite spells them; null stays NULL. */
  private static List<Object> doubles(Double... vs) {
    List<Object> out = new ArrayList<>();
    for (Double v : vs) {
      out.add(v == null ? null : d(v));
    }
    return out;
  }

  private void add(String file, String name, String note, String error, Map<String, Object> c) {
    Map<String, Object> full = new LinkedHashMap<>();
    full.put("id", file + "/" + name);
    full.put("op", file);
    full.put("note", note);
    full.putAll(c);
    Map<String, Object> expect = EngineRunner.evaluate(full);
    Object actualError = expect.get("error");
    if (error == null ? actualError != null : !error.equals(actualError)) {
      throw new AssertionError(full.get("id") + ": wanted error " + error + ", got " + expect);
    }
    full.put("expect", expect);
    List<Map<String, Object>> cases = files.computeIfAbsent(file, k -> new ArrayList<>());
    for (Map<String, Object> other : cases) {
      if (other.get("id").equals(full.get("id"))) {
        throw new AssertionError("duplicate id " + full.get("id"));
      }
    }
    cases.add(full);
  }

  private void agg(String name, String note, String error, String type, Object level,
      List<Object> values) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("function", AGG);
    c.put("type", type);
    c.put("values", values);
    if (level != DEFAULT_LEVEL) {
      c.put("accuracy_level", level);
    }
    add("aggregate", name, note, error, c);
  }

  private void mergeAgg(String name, String note, String error, Object... sketches) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("function", MERGE_AGG);
    c.put("type", "sketch");
    c.put("values", list(sketches));
    add("aggregate", name, note, error, c);
  }

  private void scalar(String name, String note, String error, String function, Object... args) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("function", "euler_sketch_" + function);
    c.put("args", list(args));
    add("scalar", name, note, error, c);
  }

  /** A case of euler_approx_percentile or euler_approx_percentiles; qKey is "q" or "q_rows". */
  private void pct(String name, String note, String error, String function, String type, Object level,
      List<Object> values, String qKey, Object q) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("function", "euler_approx_" + function);
    c.put("type", type);
    c.put("values", values);
    if (level != DEFAULT_LEVEL) {
      c.put("accuracy_level", level);
    }
    c.put(qKey, q);
    add("aggregate", name, note, error, c);
  }

  // ------------------------------------------------------------------ aggregate.json

  private void aggCases() {
    List<Object> worked = doubles(1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5);

    agg("agg-worked-example", "the SPEC worked example with no level argument: level 5, the 14 bytes",
        null, "double", DEFAULT_LEVEL, worked);
    agg("agg-level-5", "level 5 spelled out gives the same bytes", null, "double", "5", worked);
    agg("agg-level-1", "level 1 is m = 1, the coarsest", null, "double", "1", worked);
    agg("agg-level-4", "level 4 is m = 8", null, "double", "4", worked);
    agg("agg-level-16", "level 16 is m = 32768, the finest, and not the scaling factor 16", null,
        "double", "16", worked);

    // Skipped inputs, and building over nothing.
    agg("agg-skips-null-nan-infinity", "NULL, NaN and both infinities are skipped; 1.0 and 2.0 count",
        null, "double", DEFAULT_LEVEL,
        doubles(1.0, null, Double.NaN, Double.POSITIVE_INFINITY, 2.0, Double.NEGATIVE_INFINITY, null));
    agg("agg-no-rows", "no rows: NULL, not an empty sketch", null, "double", DEFAULT_LEVEL, list());
    agg("agg-no-rows-with-level", "no rows at level 9: still NULL", null, "double", "9", list());
    agg("agg-only-nulls", "only NULLs: NULL", null, "double", DEFAULT_LEVEL, doubles(null, null, null));
    agg("agg-nothing-countable", "NULL, NaN and infinities only: nothing was counted, so NULL", null,
        "double", DEFAULT_LEVEL,
        doubles(Double.NaN, null, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY));
    agg("agg-only-zeros", "zeros are countable: a sketch with a zero count of 3", null, "double",
        DEFAULT_LEVEL, doubles(0.0, -0.0, 0.0));
    agg("agg-one-value", "a single value", null, "double", DEFAULT_LEVEL, doubles(42.0));
    agg("agg-extremes", "the largest and smallest finite doubles of both signs", null, "double",
        DEFAULT_LEVEL,
        doubles(Double.MAX_VALUE, -Double.MAX_VALUE, Double.MIN_VALUE, -Double.MIN_VALUE,
            Double.MIN_NORMAL));

    // Whole numbers go through the library's conversion, never an engine cast.
    agg("agg-tinyint", "8-bit integers, with NULL", null, "tinyint", DEFAULT_LEVEL,
        list("-128", "-1", "0", null, "1", "127"));
    agg("agg-smallint", "16-bit integers", null, "smallint", DEFAULT_LEVEL,
        list("-32768", "0", "255", "32767"));
    agg("agg-integer", "32-bit integers", null, "integer", DEFAULT_LEVEL,
        list("-2147483648", "-1", "0", "1", "1000000", "2147483647", null));
    agg("agg-bigint", "64-bit integers, both ends of the range", null, "bigint", DEFAULT_LEVEL,
        list("-9223372036854775808", "-1", "0", "1", "9223372036854775807"));
    agg("agg-bigint-tie-to-even", "2^53 + 1 is a tie and becomes 2^53; at level 16 the neighbours "
        + "2^53 + 3 (to 2^53 + 4) and 2^62 + 2^8 stay apart only when rounding is exact", null,
        "bigint", "16",
        list("9007199254740993", "9007199254740995", "4611686018427388160", "-9007199254740993"));
    agg("agg-integer-level-12", "whole numbers at a fine level", null, "integer", "12",
        list("1", "2", "3", "5", "8", "13", "21", "34", "55", "89"));

    // Floats widen to doubles exactly.
    agg("agg-real", "32-bit floats: 0.1f is 0x1.99999ap-4 as a double, not the double 0.1", null,
        "real", DEFAULT_LEVEL,
        doubles((double) 0.1f, (double) 1.5f, (double) -2.75f, (double) Float.MAX_VALUE,
            (double) Float.MIN_VALUE, null));
    agg("agg-real-skips-nan-infinity", "a float NaN and float infinities are skipped", null, "real",
        DEFAULT_LEVEL,
        doubles(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 3.0));
    agg("agg-real-nothing-countable", "float NaN only: NULL", null, "real", DEFAULT_LEVEL,
        doubles(Double.NaN));

    // Decimals: the exact value, rounded once.
    agg("agg-decimal-5-2", "decimal(5,2): 1.01 becomes the double nearest 1.01", null, "decimal(5,2)",
        DEFAULT_LEVEL, list("1.00", "1.01", "1.03", "-1.50", "0.00", null, "999.99"));
    agg("agg-decimal-18-0", "decimal(18,0): whole numbers stored as decimals", null, "decimal(18,0)",
        DEFAULT_LEVEL, list("1", "-1", "999999999999999999", "0"));
    agg("agg-decimal-38-0", "decimal(38,0): 38 digits, far beyond a 64-bit integer", null,
        "decimal(38,0)", DEFAULT_LEVEL,
        list("99999999999999999999999999999999999999", "-99999999999999999999999999999999999999",
            "18446744073709551617", "1"));
    agg("agg-decimal-38-38", "decimal(38,38): 38 digits after the point", null, "decimal(38,38)",
        DEFAULT_LEVEL,
        list("0.99999999999999999999999999999999999999", "0.00000000000000000000000000000000000001",
            "-0.50000000000000000000000000000000000000"));
    agg("agg-decimal-38-10-level-16", "decimal(38,10) at level 16: 9007199254740993.0000000000 is "
        + "the 2^53 + 1 tie, and 0.1000000000 must land where the double 0.1 does", null,
        "decimal(38,10)", "16",
        list("9007199254740993.0000000000", "0.1000000000", "1234567890123456789012345678.0123456789",
            "-0.0000000001"));
    agg("agg-decimal-zero-only", "decimal zeros of either sign count as zero", null, "decimal(10,3)",
        DEFAULT_LEVEL, list("0.000", "-0.000"));

    // The accuracy level must be a constant whole number from 1 to 16.
    agg("agg-error-level-0", "level 0 is below the ladder", "invalid_accuracy_level", "double", "0",
        doubles(1.0));
    agg("agg-error-level-17", "level 17 is above the ladder", "invalid_accuracy_level", "double", "17",
        doubles(1.0));
    agg("agg-error-level-negative", "level -1", "invalid_accuracy_level", "double", "-1", doubles(1.0));
    agg("agg-error-level-32", "32 is a valid scaling factor but not a level", "invalid_accuracy_level",
        "double", "32", doubles(1.0));
    agg("agg-error-level-32768", "32768 is the largest scaling factor, not a level",
        "invalid_accuracy_level", "double", "32768", doubles(1.0));
    agg("agg-error-level-null", "a NULL level is an error, not the default", "invalid_accuracy_level",
        "double", null, doubles(1.0));
    agg("agg-error-level-varies", "a level that varies by row", "invalid_accuracy_level", "double",
        list("5", "6"), doubles(1.0, 2.0));
    agg("agg-error-level-column", "a level read from a column is not a constant, even when every "
        + "row holds 5", "invalid_accuracy_level", "double", list("5", "5"), doubles(1.0, 2.0));
  }

  private void mergeAggCases() {
    String worked = sk(16, boxed(WORKED));

    mergeAgg("merge-agg-no-rows", "no rows: NULL, because there is no factor to give a result", null);
    mergeAgg("merge-agg-only-nulls", "only NULL sketches: NULL", null, null, null);
    mergeAgg("merge-agg-one", "one sketch comes back unchanged", null, worked);
    mergeAgg("merge-agg-one-non-canonical", "one non-canonical sketch comes back canonical", null,
        NON_CANONICAL);
    mergeAgg("merge-agg-skips-nulls", "NULLs between sketches are skipped", null,
        null, sk(16, 1.0, 2.0), null, sk(16, 2.0, 3.0), null);
    mergeAgg("merge-agg-three-equal", "three sketches at one factor", null,
        sk(16, 1.0, 2.0, 3.0), sk(16, 10.0, 20.0, -5.0), sk(16, 0.0, 2.0));
    mergeAgg("merge-agg-daily-into-monthly", "the worked example five times: every count times 5", null,
        worked, worked, worked, worked, worked);
    mergeAgg("merge-agg-one-empty", "one empty sketch: an empty sketch, not NULL", null, sk(16));
    mergeAgg("merge-agg-empty-and-null", "an empty sketch among NULLs: still an empty sketch", null,
        null, sk(64), null);
    mergeAgg("merge-agg-empties-coarsest", "empty sketches at 64, 16 and 256 give an empty sketch at 16",
        null, sk(64), sk(16), sk(256));
    mergeAgg("merge-agg-empty-drags-down", "an empty m=4 sketch drags the result down to m=4", null,
        worked, sk(4), sk(32, boxed(WORKED)));
    mergeAgg("merge-agg-levels-fold", "levels 5, 7 and 3 over the same spread fold to level 3", null,
        sk(16, spread()), sk(64, spread()), sk(4, spread()));
    mergeAgg("merge-agg-fold-32-into-16", "the worked example at m=16 and at m=32", null,
        worked, sk(32, boxed(WORKED)));
    mergeAgg("merge-agg-off-ladder-chain", "factors 48, 24 and 6 all divide one another: merged at 6",
        null, sk(48, spread()), sk(24, 1.0, 1.5), sk(6, 2.0));
    mergeAgg("merge-agg-count-largest-allowed", "2^56 - 2 plus 1 is the largest count", null,
        sk(16, rep(1.0, MAX_COUNT - 1)), sk(16, 1.0));

    mergeAgg("merge-agg-error-factors-16-24", "neither of 16 and 24 divides the other",
        "incompatible_factors", sk(16, 1.0), sk(24, 1.0, 1.5));
    mergeAgg("merge-agg-error-factors-empty", "two empty sketches still cannot merge across 16 and 24",
        "incompatible_factors", sk(16), sk(24));
    mergeAgg("merge-agg-error-factors-4-6-2", "4 and 6 do not divide one another; 2 arriving last "
        + "does not rescue them", "incompatible_factors", sk(4, 1.0), sk(6, 1.0), sk(2, 1.0));
    mergeAgg("merge-agg-error-factors-2-4-6", "the same three with 2 first: merging in row order would "
        + "succeed, but 4 and 6 still conflict, so the result never depends on order",
        "incompatible_factors", sk(2, 1.0), sk(4, 1.0), sk(6, 1.0));
    mergeAgg("merge-agg-error-factors-4-2-6", "and with 2 in the middle", "incompatible_factors",
        sk(4, 1.0), sk(2, 1.0), sk(6, 1.0));
    mergeAgg("merge-agg-error-malformed", "a malformed sketch is an error, never NULL or empty",
        "malformed_sketch", worked, MALFORMED);
    mergeAgg("merge-agg-error-malformed-only", "a single malformed sketch", "malformed_sketch",
        MALFORMED);
    mergeAgg("merge-agg-error-malformed-among-nulls", "NULLs do not hide a malformed sketch",
        "malformed_sketch", null, "01 00 10 00", null);
    mergeAgg("merge-agg-error-count-limit", "2^56 - 1 plus 1 in one bucket", "count_limit",
        sk(16, rep(1.0, MAX_COUNT)), sk(16, 1.0));
    mergeAgg("merge-agg-error-total-overflow", "2^63 - 1 plus 1 in all", "total_overflow",
        largestTotal(127), sk(16, -1.0));
  }

  // ------------------------------------------------------------------ scalar.json

  private void scalarCases() {
    String worked = sk(16, boxed(WORKED));
    String empty = sk(16);
    String offLadder = sk(24, 1.0, 1.5);

    // euler_sketch_merge
    scalar("merge-fold-32-into-16", "the worked example at m=16 and at m=32", null, "merge",
        worked, sk(32, boxed(WORKED)));
    scalar("merge-equal", "equal factors, shared buckets add", null, "merge",
        sk(16, 1.0, 2.0, 2.0, 0.0, -7.0), sk(16, 2.0, 3.0, 0.0, 0.0, -7.0));
    scalar("merge-empty-and-empty", "two empty sketches give an empty sketch", null, "merge", empty, empty);
    scalar("merge-empty-coarser", "an empty m=4 sketch drags the result down to m=4", null, "merge",
        sk(4), worked);
    scalar("merge-non-canonical", "non-canonical inputs, canonical output", null, "merge",
        NON_CANONICAL, NON_CANONICAL);
    scalar("merge-null-first", "NULL first argument: NULL", null, "merge", null, worked);
    scalar("merge-null-second", "NULL second argument: NULL", null, "merge", worked, null);
    scalar("merge-null-both", "both NULL: NULL", null, "merge", null, null);
    scalar("merge-error-factors", "neither of 16 and 24 divides the other", "incompatible_factors",
        "merge", sk(16, 1.0), offLadder);
    scalar("merge-error-malformed-first", "malformed first argument", "malformed_sketch", "merge",
        MALFORMED, worked);
    scalar("merge-error-malformed-second", "malformed second argument", "malformed_sketch", "merge",
        worked, MALFORMED);
    scalar("merge-error-count-limit", "2^56 - 1 plus 1 in one bucket", "count_limit", "merge",
        sk(16, rep(1.0, MAX_COUNT)), sk(16, 1.0));
    scalar("merge-error-total-overflow", "2^63 - 1 plus 1 in all", "total_overflow", "merge",
        largestTotal(127), sk(16, -1.0));

    // euler_sketch_quantile
    double[] usual = {0.0, 0.25, 0.5, 0.9, 1.0};
    for (double q : usual) {
      scalar("quantile-worked-q" + Double.toString(q).replace('.', '_'),
          "the worked example at q = " + q, null, "quantile", worked, d(q));
    }
    scalar("quantile-negative-zero", "q = -0 is 0", null, "quantile", worked, d(-0.0));
    scalar("quantile-off-ladder", "a sketch off the ladder is read like any other", null, "quantile",
        offLadder, d(0.5));
    scalar("quantile-top-bucket", "the largest finite double at m=1: the estimate is capped, never "
        + "infinite", null, "quantile", sk(1, Double.MAX_VALUE), d(1.0));
    scalar("quantile-empty", "an empty sketch: NULL", null, "quantile", empty, d(0.5));
    scalar("quantile-null-sketch", "NULL sketch: NULL", null, "quantile", null, d(0.5));
    scalar("quantile-null-q", "NULL q: NULL", null, "quantile", worked, null);
    scalar("quantile-null-sketch-bad-q", "a NULL argument gives NULL before q is looked at", null,
        "quantile", null, d(1.5));
    scalar("quantile-null-q-malformed", "a NULL argument gives NULL before the bytes are read", null,
        "quantile", MALFORMED, null);
    scalar("quantile-error-q-above-1", "q = 1 + one ulp", "invalid_quantile", "quantile", worked,
        d(Math.nextUp(1.0)));
    scalar("quantile-error-q-negative", "q = -0.5", "invalid_quantile", "quantile", worked, d(-0.5));
    scalar("quantile-error-q-nan", "q = NaN", "invalid_quantile", "quantile", worked, "NaN");
    scalar("quantile-error-q-infinity", "q = Infinity", "invalid_quantile", "quantile", worked,
        "Infinity");
    scalar("quantile-error-empty-bad-q", "an invalid q is an error even on an empty sketch",
        "invalid_quantile", "quantile", empty, d(2.0));
    scalar("quantile-error-empty-nan", "q = NaN on an empty sketch is an error, not NULL",
        "invalid_quantile", "quantile", empty, "NaN");
    scalar("quantile-error-malformed", "malformed bytes", "malformed_sketch", "quantile", MALFORMED,
        d(0.5));
    scalar("quantile-error-truncated", "a sketch cut short", "malformed_sketch", "quantile",
        "01 2a 10 01 04 00 05", d(0.5));

    // euler_sketch_quantiles
    scalar("quantiles-worked", "five quantiles in the order asked", null, "quantiles", worked,
        doubles(0.0, 0.25, 0.5, 0.9, 1.0));
    scalar("quantiles-order-and-repeats", "order and repeats are kept", null, "quantiles", worked,
        doubles(1.0, 0.5, 0.5, 0.0));
    scalar("quantiles-null-elements", "a NULL element gives NULL in that position", null, "quantiles",
        worked, doubles(0.5, null, 0.9, null));
    scalar("quantiles-all-null-elements", "only NULL elements", null, "quantiles", worked,
        doubles(null, null));
    scalar("quantiles-empty-array", "an empty array gives an empty array", null, "quantiles", worked,
        list());
    scalar("quantiles-empty-sketch", "an empty sketch gives NULL in every position", null, "quantiles",
        empty, doubles(0.0, 0.5, 1.0));
    scalar("quantiles-empty-sketch-empty-array", "an empty sketch and an empty array: an empty array",
        null, "quantiles", empty, list());
    scalar("quantiles-null-array", "a NULL array: NULL", null, "quantiles", worked, null);
    scalar("quantiles-null-sketch", "a NULL sketch: NULL", null, "quantiles", null, doubles(0.5));
    scalar("quantiles-error-one-bad", "one out-of-range element fails the whole call",
        "invalid_quantile", "quantiles", worked, doubles(0.5, 1.5, 0.9));
    scalar("quantiles-error-nan", "a NaN element fails the whole call", "invalid_quantile", "quantiles",
        worked, list(d(0.5), "NaN"));
    scalar("quantiles-error-empty-sketch-bad", "an invalid element is an error even on an empty sketch",
        "invalid_quantile", "quantiles", empty, doubles(null, -0.1));
    scalar("quantiles-error-malformed", "malformed bytes", "malformed_sketch", "quantiles", MALFORMED,
        doubles(0.5));
    scalar("quantiles-error-malformed-empty-array", "malformed bytes are an error even when no "
        + "quantile is asked for", "malformed_sketch", "quantiles", MALFORMED, list());

    // euler_sketch_count
    scalar("count-worked", "ten values", null, "count", worked);
    scalar("count-empty", "an empty sketch counts 0", null, "count", empty);
    scalar("count-largest", "2^63 - 1, the largest total, fits a signed 64-bit integer", null, "count",
        largestTotal(127));
    scalar("count-null", "NULL: NULL", null, "count", (Object) null);
    scalar("count-error-malformed", "malformed bytes", "malformed_sketch", "count", MALFORMED);
    scalar("count-error-short", "two bytes are not a sketch", "malformed_sketch", "count", "01 00");

    // euler_sketch_accuracy
    scalar("accuracy-level-5", "level 5: about 0.0099997", null, "accuracy", worked);
    scalar("accuracy-level-1", "level 1: about 0.1586", null, "accuracy", sk(1));
    scalar("accuracy-level-16", "level 16: about 0.0000049", null, "accuracy", sk(32768, 1.0));
    scalar("accuracy-off-ladder", "m = 24 has an accuracy although it has no level", null, "accuracy",
        offLadder);
    scalar("accuracy-null", "NULL: NULL", null, "accuracy", (Object) null);
    scalar("accuracy-error-malformed", "malformed bytes", "malformed_sketch", "accuracy", MALFORMED);

    // euler_sketch_accuracy_level
    scalar("accuracy-level-of-5", "m = 16 is level 5", null, "accuracy_level", worked);
    scalar("accuracy-level-of-1", "m = 1 is level 1", null, "accuracy_level", sk(1, 1.0));
    scalar("accuracy-level-of-16", "m = 32768 is level 16", null, "accuracy_level", sk(32768));
    scalar("accuracy-level-of-off-ladder", "m = 24 is not a power of two: NULL, not an error", null,
        "accuracy_level", offLadder);
    scalar("accuracy-level-of-null", "NULL: NULL", null, "accuracy_level", (Object) null);
    scalar("accuracy-level-error-malformed", "malformed bytes", "malformed_sketch", "accuracy_level",
        MALFORMED);

    // euler_sketch_to_text
    scalar("to-text-worked", "the worked example", null, "to_text", worked);
    scalar("to-text-empty", "the empty sketch is AQAQ", null, "to_text", empty);
    scalar("to-text-non-canonical", "the text is of the canonical bytes, whatever was passed", null,
        "to_text", NON_CANONICAL);
    scalar("to-text-null", "NULL: NULL", null, "to_text", (Object) null);
    scalar("to-text-error-malformed", "malformed bytes", "malformed_sketch", "to_text", MALFORMED);

    // euler_sketch_from_text
    scalar("from-text-worked", "the worked example's text", null, "from_text", "ASoQAQQABQB8AgcBKAA=");
    scalar("from-text-empty-sketch", "the empty sketch", null, "from_text", "AQAQ");
    scalar("from-text-spaces-and-breaks", "spaces and line breaks are ignored", null, "from_text",
        " ASoQ AQQA\nBQB8 AgcB\r\nKAA= ");
    scalar("from-text-non-canonical", "non-canonical bytes are accepted and come back canonical", null,
        "from_text", "AQQQAQADAQ==");
    scalar("from-text-null", "NULL: NULL", null, "from_text", (Object) null);
    scalar("from-text-error-not-base64", "a character outside the alphabet", "malformed_sketch",
        "from_text", "AQA*");
    scalar("from-text-error-missing-padding", "padding is required", "malformed_sketch", "from_text",
        "ASoQAQQABQB8AgcBKAA");
    scalar("from-text-error-url-alphabet", "the URL alphabet is not accepted", "malformed_sketch",
        "from_text", "AQ-_");
    scalar("from-text-error-empty-text", "empty text holds no bytes", "malformed_sketch", "from_text",
        "");
    scalar("from-text-error-malformed-bytes", "good Base64 of bytes with version 2", "malformed_sketch",
        "from_text", "AgAQ");
  }

  // ------------------------------------------------------------------ the one-call percentiles

  private void percentileCases() {
    List<Object> worked = doubles(1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5);
    String one = "percentile";
    String many = "percentiles";

    // euler_approx_percentile
    pct("percentile-worked-median", "the median of the worked example at the default level: what "
        + "euler_sketch_quantile returns for the sketch euler_sketch_agg builds", null, one, "double",
        DEFAULT_LEVEL, worked, "q", d(0.5));
    pct("percentile-q-0", "q = 0: the lowest value's bucket", null, one, "double", DEFAULT_LEVEL, worked,
        "q", d(0.0));
    pct("percentile-q-1", "q = 1: the highest value's bucket", null, one, "double", DEFAULT_LEVEL, worked,
        "q", d(1.0));
    pct("percentile-level-1", "level 1, the coarsest", null, one, "double", "1", worked, "q", d(0.9));
    pct("percentile-level-16", "level 16, the finest, and not the scaling factor 16", null, one, "double",
        "16", worked, "q", d(0.9));
    pct("percentile-integer", "an integer column: the result is still a double", null, one, "integer",
        DEFAULT_LEVEL, list("1", "2", "3", "4", "100"), "q", d(0.5));
    pct("percentile-bigint-beyond-2-53", "bigint values go through the library's conversion", null, one,
        "bigint", DEFAULT_LEVEL, list("9007199254740993", "9223372036854775807", "-9223372036854775808"),
        "q", d(1.0));
    pct("percentile-decimal", "a decimal column", null, one, "decimal(10,2)", "9",
        list("1.50", "2.25", "-3.00", "0.00"), "q", d(0.75));
    pct("percentile-real", "a real column", null, one, "real", DEFAULT_LEVEL, doubles(1.5, 2.5, 0.25), "q",
        d(0.5));
    pct("percentile-skips-null-nan-infinity", "NULL, NaN and both infinities are skipped", null, one,
        "double", DEFAULT_LEVEL,
        doubles(1.0, null, Double.NaN, Double.POSITIVE_INFINITY, 2.0, Double.NEGATIVE_INFINITY), "q",
        d(1.0));
    pct("percentile-no-rows", "no rows: NULL", null, one, "double", DEFAULT_LEVEL, list(), "q", d(0.5));
    pct("percentile-no-countable-values", "only NULL and NaN: NULL", null, one, "double", DEFAULT_LEVEL,
        doubles(null, Double.NaN, null), "q", d(0.5));
    pct("percentile-null-q", "a NULL q gives NULL, as euler_sketch_quantile does", null, one, "double",
        DEFAULT_LEVEL, worked, "q", null);
    pct("percentile-error-q-above-1", "q is a fraction, not a percentage: 50 is an error",
        "invalid_quantile", one, "double", DEFAULT_LEVEL, worked, "q", d(50.0));
    pct("percentile-error-q-negative", "q below 0", "invalid_quantile", one, "double", DEFAULT_LEVEL,
        worked, "q", d(-0.1));
    pct("percentile-error-q-nan", "a NaN q", "invalid_quantile", one, "double", DEFAULT_LEVEL, worked, "q",
        "NaN");
    pct("percentile-error-q-varies", "a q that varies by row", "invalid_quantile", one, "double",
        DEFAULT_LEVEL, doubles(1.0, 2.0), "q_rows", doubles(0.5, 0.9));
    pct("percentile-error-q-column", "a q read from a column is not a constant, even when every row "
        + "agrees", "invalid_quantile", one, "double", DEFAULT_LEVEL, doubles(1.0, 2.0), "q_rows",
        doubles(0.5, 0.5));
    pct("percentile-error-level-0", "level 0 is below the ladder", "invalid_accuracy_level", one,
        "double", "0", doubles(1.0), "q", d(0.5));
    pct("percentile-error-level-32", "32 is a valid scaling factor but not a level",
        "invalid_accuracy_level", one, "double", "32", doubles(1.0), "q", d(0.5));
    pct("percentile-error-level-null", "a NULL level is an error, not the default",
        "invalid_accuracy_level", one, "double", null, doubles(1.0), "q", d(0.5));
    pct("percentile-error-level-varies", "a level that varies by row", "invalid_accuracy_level", one,
        "double", list("5", "6"), doubles(1.0, 2.0), "q", d(0.5));

    // euler_approx_percentiles
    pct("percentiles-worked", "five quantiles in the order asked", null, many, "double", DEFAULT_LEVEL,
        worked, "q", doubles(0.0, 0.25, 0.5, 0.9, 1.0));
    pct("percentiles-order-and-repeats", "order and repeats are kept", null, many, "double",
        DEFAULT_LEVEL, worked, "q", doubles(1.0, 0.5, 0.5, 0.0));
    pct("percentiles-level-9", "level 9", null, many, "double", "9", worked, "q", doubles(0.1, 0.9));
    pct("percentiles-decimal", "a decimal column", null, many, "decimal(10,2)", DEFAULT_LEVEL,
        list("1.50", "2.25", "-3.00", "0.00"), "q", doubles(0.0, 0.5, 1.0));
    pct("percentiles-null-elements", "a NULL element gives NULL in that position", null, many, "double",
        DEFAULT_LEVEL, worked, "q", doubles(0.5, null, 0.9, null));
    pct("percentiles-empty-array", "an empty array gives an empty array", null, many, "double",
        DEFAULT_LEVEL, worked, "q", list());
    pct("percentiles-null-array", "a NULL array: NULL", null, many, "double", DEFAULT_LEVEL, worked, "q",
        null);
    pct("percentiles-no-rows", "no rows: NULL, not an array of NULLs", null, many, "double",
        DEFAULT_LEVEL, list(), "q", doubles(0.5, 0.9));
    pct("percentiles-no-countable-values", "only NULLs: NULL", null, many, "double", DEFAULT_LEVEL,
        doubles(null, null), "q", doubles(0.5, 0.9));
    pct("percentiles-error-one-bad", "one out-of-range element fails the whole call", "invalid_quantile",
        many, "double", DEFAULT_LEVEL, worked, "q", doubles(0.5, 1.5, 0.9));
    pct("percentiles-error-nan", "a NaN element fails the whole call", "invalid_quantile", many, "double",
        DEFAULT_LEVEL, worked, "q", list(d(0.5), "NaN"));
    pct("percentiles-error-array-varies", "an array that varies by row", "invalid_quantile", many,
        "double", DEFAULT_LEVEL, doubles(1.0, 2.0), "q_rows", list(doubles(0.5), doubles(0.5, 0.9)));
    pct("percentiles-error-array-column", "an array read from a column is not a constant, even when "
        + "every row agrees", "invalid_quantile", many, "double", DEFAULT_LEVEL, doubles(1.0, 2.0),
        "q_rows", list(doubles(0.5, 0.9), doubles(0.5, 0.9)));
    pct("percentiles-error-level-17", "level 17 is above the ladder", "invalid_accuracy_level", many,
        "double", "17", doubles(1.0), "q", doubles(0.5));
  }

  // ------------------------------------------------------------------ the added scalar functions

  private void addedScalarCases() {
    String worked = sk(16, boxed(WORKED));
    String empty = sk(16);
    String offLadder = sk(24, 1.0, 1.5);
    String inf = d(Double.POSITIVE_INFINITY);
    String minusInf = d(Double.NEGATIVE_INFINITY);

    // euler_sketch_rank_bounds
    scalar("rank-bounds-worked", "the worked example at 1.03: its bucket holds two of ten values", null,
        "rank_bounds", worked, d(1.03));
    scalar("rank-bounds-between-buckets", "1.5 is in a bucket no value fell in: the bounds meet", null,
        "rank_bounds", worked, d(1.5));
    scalar("rank-bounds-zero", "0 is in the zero bucket", null, "rank_bounds", worked, d(0.0));
    scalar("rank-bounds-negative", "-1.5, the one negative value", null, "rank_bounds", worked, d(-1.5));
    scalar("rank-bounds-below-all", "below every value: 0 and 0", null, "rank_bounds", worked, d(-100.0));
    scalar("rank-bounds-above-all", "above every value: 1 and 1", null, "rank_bounds", worked, d(100.0));
    scalar("rank-bounds-minus-infinity", "-Infinity: 0 and 0", null, "rank_bounds", worked, minusInf);
    scalar("rank-bounds-plus-infinity", "+Infinity: 1 and 1", null, "rank_bounds", worked, inf);
    scalar("rank-bounds-thirds", "one of three values: 1/3 rounded down and 2/3 rounded up", null,
        "rank_bounds", sk(16, 1.0, 2.0, 3.0), d(2.0));
    scalar("rank-bounds-off-ladder", "a sketch off the ladder", null, "rank_bounds", offLadder, d(1.2));
    scalar("rank-bounds-empty", "an empty sketch: NULL", null, "rank_bounds", empty, d(1.0));
    scalar("rank-bounds-null-sketch", "a NULL sketch: NULL", null, "rank_bounds", null, d(1.0));
    scalar("rank-bounds-null-value", "a NULL value: NULL", null, "rank_bounds", worked, null);
    scalar("rank-bounds-error-nan", "a NaN value is an error", "invalid_value", "rank_bounds", worked,
        "NaN");
    scalar("rank-bounds-error-nan-empty", "a NaN value is an error even on an empty sketch",
        "invalid_value", "rank_bounds", empty, "NaN");
    scalar("rank-bounds-error-malformed", "malformed bytes", "malformed_sketch", "rank_bounds", MALFORMED,
        d(1.0));

    // euler_sketch_count_between_bounds
    scalar("count-between-worked", "above 1.0 and at or below 1.04 in the worked example", null,
        "count_between_bounds", worked, d(1.0), d(1.04));
    scalar("count-between-whole-buckets", "thresholds in buckets no value fell in: the bounds meet", null,
        "count_between_bounds", worked, d(0.5), d(1.5));
    scalar("count-between-same-bucket", "both thresholds in one bucket: 0 to that bucket's count", null,
        "count_between_bounds", worked, d(1.0), d(1.001));
    scalar("count-between-equal", "low equal to high: 0 and 0", null, "count_between_bounds", worked,
        d(1.0), d(1.0));
    scalar("count-between-infinities", "-Infinity to +Infinity: everything", null, "count_between_bounds",
        worked, minusInf, inf);
    scalar("count-between-null-low", "a NULL low means no lower limit", null, "count_between_bounds",
        worked, null, d(1.02));
    scalar("count-between-null-high", "a NULL high means no upper limit", null, "count_between_bounds",
        worked, d(1.02), null);
    scalar("count-between-null-both", "both thresholds NULL: everything", null, "count_between_bounds",
        worked, null, null);
    scalar("count-between-across-zero", "from a negative threshold to a positive one", null,
        "count_between_bounds", worked, d(-1.5), d(1.0));
    scalar("count-between-largest", "the largest total fits a signed 64-bit integer", null,
        "count_between_bounds", largestTotal(127), null, null);
    scalar("count-between-empty", "an empty sketch: 0 and 0, not NULL", null, "count_between_bounds",
        empty, d(1.0), d(2.0));
    scalar("count-between-null-sketch", "a NULL sketch: NULL", null, "count_between_bounds", null, d(1.0),
        d(2.0));
    scalar("count-between-null-sketch-null-thresholds", "a NULL sketch with NULL thresholds: NULL", null,
        "count_between_bounds", null, null, null);
    scalar("count-between-error-low-above-high", "low above high is an error", "invalid_range",
        "count_between_bounds", worked, d(2.0), d(1.0));
    scalar("count-between-error-nan-low", "a NaN low is an error", "invalid_value",
        "count_between_bounds", worked, "NaN", d(1.0));
    scalar("count-between-error-nan-high", "a NaN high is an error", "invalid_value",
        "count_between_bounds", worked, d(1.0), "NaN");
    scalar("count-between-error-malformed", "malformed bytes", "malformed_sketch", "count_between_bounds",
        MALFORMED, d(1.0), d(2.0));
    scalar("count-between-error-malformed-null-thresholds", "malformed bytes are an error although both "
        + "thresholds are NULL: a NULL threshold is a value here", "malformed_sketch",
        "count_between_bounds", MALFORMED, null, null);

    // euler_sketch_quantile_with_bounds
    scalar("quantile-with-bounds-median", "the median of the worked example: the value euler_sketch_quantile "
        + "returns, its bucket's edges and its ranks", null, "quantile_with_bounds", worked, d(0.5));
    scalar("quantile-with-bounds-q-0", "q = 0 lands in the negative store: the value bounds are negated "
        + "and swapped", null, "quantile_with_bounds", worked, d(0.0));
    scalar("quantile-with-bounds-q-1", "q = 1", null, "quantile_with_bounds", worked, d(1.0));
    scalar("quantile-with-bounds-zero", "a quantile in the zero bucket: bounds of minus and plus the "
        + "zero threshold", null, "quantile_with_bounds", sk(16, -1.0, 0.0, 0.0, 0.0, 1.0), d(0.5));
    scalar("quantile-with-bounds-largest-double", "the top bucket's upper edge is capped at the largest "
        + "finite double", null, "quantile_with_bounds", sk(16, Double.MAX_VALUE), d(0.5));
    scalar("quantile-with-bounds-off-ladder", "a sketch off the ladder", null, "quantile_with_bounds",
        offLadder, d(0.5));
    scalar("quantile-with-bounds-empty", "an empty sketch: NULL", null, "quantile_with_bounds", empty,
        d(0.5));
    scalar("quantile-with-bounds-null-sketch", "a NULL sketch: NULL", null, "quantile_with_bounds", null,
        d(0.5));
    scalar("quantile-with-bounds-null-q", "a NULL q: NULL", null, "quantile_with_bounds", worked, null);
    scalar("quantile-with-bounds-error-q", "q above 1", "invalid_quantile", "quantile_with_bounds", worked,
        d(1.5));
    scalar("quantile-with-bounds-error-empty-bad-q", "an invalid q is an error even on an empty sketch",
        "invalid_quantile", "quantile_with_bounds", empty, "NaN");
    scalar("quantile-with-bounds-error-malformed", "malformed bytes", "malformed_sketch",
        "quantile_with_bounds", MALFORMED, d(0.5));

    // euler_sketch_sum, euler_sketch_mean and the two with bounds
    String ones = sk(16, rep(1.0, 100));
    String mixed = sk(16, 5.0, -5.0, 2.0);
    String tooLarge = sk(16, rep(Double.MAX_VALUE, 3));
    for (String f : new String[] {"sum", "mean", "sum_with_bounds", "mean_with_bounds"}) {
      String id = f.replace('_', '-');
      scalar(id + "-worked", "the worked example", null, f, worked);
      scalar(id + "-ones", "a hundred ones: an estimate within the accuracy, about 1% high at level 5, "
          + "not an exact total", null, f, ones);
      scalar(id + "-mixed-signs", "values of both signs", null, f, mixed);
      scalar(id + "-only-zeros", "only zeros: the estimate is 0, the bounds are the zero threshold's", null,
          f, sk(16, rep(0.0, 7)));
      scalar(id + "-off-ladder", "a sketch off the ladder", null, f, offLadder);
      scalar(id + "-empty", "an empty sketch: NULL", null, f, empty);
      scalar(id + "-null", "NULL: NULL", null, f, (Object) null);
      scalar(id + "-error-malformed", "malformed bytes", "malformed_sketch", f, MALFORMED);
      boolean sum = f.startsWith("sum");
      scalar(id + (sum ? "-error-too-large" : "-of-largest-doubles"),
          sum ? "three of the largest finite double: too large for a double"
              : "three of the largest finite double: the mean never overflows",
          sum ? "sum_too_large" : null, f, tooLarge);
    }

    // euler_sketch_subtract
    String six = sk(16, 3.0, 4.0, 5.0, 5.0, 0.0, -2.0);
    scalar("subtract-undoes-merge", "the worked example merged with six more values, minus those six, is "
        + "the worked example", null, "subtract", ConformanceCases.merged(worked, six), six);
    scalar("subtract-from-itself", "a sketch minus itself is an empty sketch, not NULL", null, "subtract",
        worked, worked);
    scalar("subtract-empty", "subtracting an empty sketch changes nothing", null, "subtract", worked,
        empty);
    scalar("subtract-fold-a", "a at m=64 minus b at m=16: the result has the coarser factor", null,
        "subtract", sk(64, 1.0, 2.0, 3.0), sk(16, 2.0));
    scalar("subtract-fold-b", "b at m=32 is folded to m=16 before its counts come out", null, "subtract",
        worked, sk(32, 1.0, 2.0));
    scalar("subtract-off-ladder", "m=24 minus m=8", null, "subtract", offLadder, sk(8, 1.5));
    scalar("subtract-non-canonical", "non-canonical bytes are accepted and the result is canonical", null,
        "subtract", NON_CANONICAL, empty);
    scalar("subtract-null-a", "a NULL first argument: NULL", null, "subtract", null, worked);
    scalar("subtract-null-b", "a NULL second argument: NULL", null, "subtract", worked, null);
    scalar("subtract-error-negative-count", "b has a value a does not have", "negative_count", "subtract",
        worked, sk(16, 7.0));
    scalar("subtract-error-from-empty", "anything from an empty sketch", "negative_count", "subtract",
        empty, worked);
    scalar("subtract-error-factors", "neither factor divides the other", "incompatible_factors",
        "subtract", worked, offLadder);
    scalar("subtract-error-malformed-a", "malformed bytes first", "malformed_sketch", "subtract",
        MALFORMED, worked);
    scalar("subtract-error-malformed-b", "malformed bytes second", "malformed_sketch", "subtract", worked,
        MALFORMED);

    // euler_sketch_ab_mann_whitney
    String low = sk(16, 1.0, 2.0, 3.0);
    String high = sk(16, 4.0, 5.0, 6.0);
    scalar("mann-whitney-complete-separation", "A = 1, 2, 3 against B = 4, 5, 6: no A value is larger",
        null, "ab_mann_whitney", low, high);
    scalar("mann-whitney-swapped", "the same swapped: probability 1, the same p", null, "ab_mann_whitney",
        high, low);
    scalar("mann-whitney-ties", "values in one bucket count as ties, and the bounds show them", null,
        "ab_mann_whitney", sk(16, 1.0, 2.0, 2.0), sk(16, 2.0, 3.0));
    scalar("mann-whitney-worked", "the worked example against six other values", null, "ab_mann_whitney",
        worked, six);
    scalar("mann-whitney-one-bucket", "every value of both sketches in one bucket: the p-value is NULL, "
        + "the other fields are not", null, "ab_mann_whitney", sk(16, 1.0, 1.0), sk(16, 1.0));
    scalar("mann-whitney-identical", "a sketch against itself: probability 0.5 and p exactly 1", null,
        "ab_mann_whitney", worked, worked);
    scalar("mann-whitney-fold", "A at m=64 is folded to m=4 first", null, "ab_mann_whitney",
        sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0), sk(4, 1.0, 1.15, 2.5, 2.5));
    scalar("mann-whitney-large-counts", "counts of 2^40", null, "ab_mann_whitney",
        sk(16, rep(1.0, 1L << 40), rep(2.0, 3L << 40)), sk(16, rep(1.0, 3L << 40), rep(2.0, 1L << 40)));
    scalar("mann-whitney-empty-a", "an empty A: NULL, not a row of NULLs", null, "ab_mann_whitney", empty,
        low);
    scalar("mann-whitney-empty-b", "an empty B: NULL", null, "ab_mann_whitney", low, empty);
    scalar("mann-whitney-null-a", "a NULL A: NULL", null, "ab_mann_whitney", null, low);
    scalar("mann-whitney-null-b", "a NULL B: NULL", null, "ab_mann_whitney", low, null);
    scalar("mann-whitney-error-factors", "neither factor divides the other", "incompatible_factors",
        "ab_mann_whitney", low, offLadder);
    scalar("mann-whitney-error-factors-empty", "the factors are checked before emptiness",
        "incompatible_factors", "ab_mann_whitney", empty, sk(24));
    scalar("mann-whitney-error-malformed", "malformed bytes", "malformed_sketch", "ab_mann_whitney", low,
        MALFORMED);

    // euler_sketch_ab_threshold_test
    String a = sk(16, rep(1.0, 70), rep(10.0, 30));
    String b = sk(16, rep(1.0, 110), rep(10.0, 90));
    scalar("threshold-test-two-shares", "30 of 100 against 90 of 200 above 5: z^2 = 6.25, p about 0.0124",
        null, "ab_threshold_test", a, b, d(5.0));
    scalar("threshold-test-swapped", "the same swapped: the shares swap, p is the same", null,
        "ab_threshold_test", b, a, d(5.0));
    scalar("threshold-test-in-a-bucket", "the split is at the top of the threshold's bucket: nothing is "
        + "above 10, so the p-value is NULL and the shares are 0", null, "ab_threshold_test", a, b, d(10.0));
    scalar("threshold-test-minus-infinity", "-Infinity: everything is above", null, "ab_threshold_test", a,
        b, minusInf);
    scalar("threshold-test-equal-shares", "a sketch against itself: p is exactly 1", null,
        "ab_threshold_test", a, a, d(5.0));
    scalar("threshold-test-fold", "the threshold is placed with the coarser factor", null,
        "ab_threshold_test", sk(64, 1.0, 1.05, 1.1, 1.2, 2.0, 3.0), sk(4, 1.0, 1.15, 2.5, 2.5), d(1.1));
    scalar("threshold-test-empty-a", "an empty A: NULL", null, "ab_threshold_test", empty, a, d(5.0));
    scalar("threshold-test-empty-b", "an empty B: NULL", null, "ab_threshold_test", a, empty, d(5.0));
    scalar("threshold-test-null-a", "a NULL A: NULL", null, "ab_threshold_test", null, b, d(5.0));
    scalar("threshold-test-null-b", "a NULL B: NULL", null, "ab_threshold_test", a, null, d(5.0));
    scalar("threshold-test-null-threshold", "a NULL threshold: NULL", null, "ab_threshold_test", a, b,
        null);
    scalar("threshold-test-error-nan", "a NaN threshold is an error", "invalid_value",
        "ab_threshold_test", a, b, "NaN");
    scalar("threshold-test-error-nan-empty", "a NaN threshold is an error even when a sketch is empty",
        "invalid_value", "ab_threshold_test", a, empty, "NaN");
    scalar("threshold-test-error-factors", "neither factor divides the other", "incompatible_factors",
        "ab_threshold_test", a, offLadder, d(5.0));
    scalar("threshold-test-error-malformed", "malformed bytes", "malformed_sketch", "ab_threshold_test",
        MALFORMED, b, d(5.0));
  }
}
