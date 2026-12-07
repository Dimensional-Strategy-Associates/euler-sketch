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
}
