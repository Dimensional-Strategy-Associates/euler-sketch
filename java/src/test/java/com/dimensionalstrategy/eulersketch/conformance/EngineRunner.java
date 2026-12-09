package com.dimensionalstrategy.eulersketch.conformance;

import com.dimensionalstrategy.eulersketch.CountBounds;
import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import com.dimensionalstrategy.eulersketch.MalformedSketchException;
import com.dimensionalstrategy.eulersketch.MannWhitneyResult;
import com.dimensionalstrategy.eulersketch.QuantileWithBounds;
import com.dimensionalstrategy.eulersketch.RankBounds;
import com.dimensionalstrategy.eulersketch.ThresholdTestResult;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The reference model of the twenty-two SQL functions: what every engine must return for a case of the
 * engine suite under {@code conformance/v1/engine/}, as "Engine integration" in docs/SPEC.md
 * defines it. It is written on the library's public API and nothing else, so it says what the
 * rules mean without depending on any engine.
 *
 * <p>{@link #evaluate} computes the {@code expect} object of a case. The generator fills
 * expectations in with it and the check below compares against it. Each engine plugin then runs
 * the same files through its own SQL.
 */
final class EngineRunner {
  static final String SUITE = "eulersketch-engine-conformance";
  static final long FORMAT = 2;
  static final long SKETCH_VERSION = 1;

  private static final Pattern DECIMAL_TYPE = Pattern.compile("decimal\\(([1-9][0-9]?),(0|[1-9][0-9]?)\\)");

  private EngineRunner() {}

  /** Thrown inside the model for a call the spec makes an error. */
  private static final class SqlError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final String code;

    SqlError(String code) {
      super(code);
      this.code = code;
    }
  }

  private static Map<String, Object> result(Object value) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("result", value);
    return out;
  }

  /** Runs a case through the model and returns what its {@code expect} object should be. */
  static Map<String, Object> evaluate(Map<String, Object> c) {
    try {
      Object op = c.get("op");
      if ("aggregate".equals(op)) {
        return result(aggregate(c));
      }
      if ("scalar".equals(op)) {
        return result(scalar(c));
      }
      throw new IllegalArgumentException(c.get("id") + ": unknown op \"" + op + "\"");
    } catch (SqlError e) {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("error", e.code);
      return out;
    }
  }

  // ------------------------------------------------------------------ the two aggregates

  private static Object aggregate(Map<String, Object> c) {
    String function = (String) c.get("function");
    String type = (String) c.get("type");
    List<?> values = (List<?>) c.get("values");
    if ("euler_sketch_agg".equals(function)) {
      EulerSketch sketch = build(c, type, values);
      return sketch == null ? null : ConformanceRunner.formatBytes(sketch.encode());
    }
    if ("euler_approx_percentile".equals(function) || "euler_approx_percentiles".equals(function)) {
      return percentile(c, type, values, "euler_approx_percentiles".equals(function));
    }
    if ("euler_sketch_merge_agg".equals(function)) {
      if (!"sketch".equals(type) || c.containsKey("accuracy_level")) {
        throw new IllegalArgumentException(c.get("id") + ": merge_agg takes one sketch column");
      }
      return mergeAll(values);
    }
    throw new IllegalArgumentException(c.get("id") + ": unknown aggregate \"" + function + "\"");
  }

  /**
   * euler_approx_percentile and euler_approx_percentiles: what euler_sketch_quantile and
   * euler_sketch_quantiles return for the sketch euler_sketch_agg builds. q is a constant: read
   * from a column ("q_rows") it is an error, as a level is.
   */
  private static Object percentile(Map<String, Object> c, String type, List<?> values, boolean several) {
    if (c.containsKey("q") == c.containsKey("q_rows")) {
      throw new IllegalArgumentException(c.get("id") + ": needs q or q_rows, not both");
    }
    EulerSketch sketch = build(c, type, values); // the level is checked first
    if (c.containsKey("q_rows")) {
      if (((List<?>) c.get("q_rows")).size() != values.size()) {
        throw new IllegalArgumentException(c.get("id") + ": one q per row");
      }
      throw new SqlError("invalid_quantile");
    }
    Object q = c.get("q");
    if (several ? q != null && !(q instanceof List) : q != null && !(q instanceof String)) {
      throw new IllegalArgumentException(c.get("id") + ": bad q");
    }
    // A q that is out of range is an error whatever the rows hold; a NULL q gives NULL.
    if (q instanceof String) {
      quantile((String) q);
    } else if (q != null) {
      for (Object one : (List<?>) q) {
        if (one != null) {
          quantile((String) one);
        }
      }
    }
    if (sketch == null || q == null) {
      return null;
    }
    if (!several) {
      return value(sketch, quantile((String) q));
    }
    List<Object> out = new ArrayList<>();
    for (Object one : (List<?>) q) {
      out.add(one == null ? null : value(sketch, quantile((String) one)));
    }
    return out;
  }

  /** euler_sketch_agg: a ladder sketch of the countable values, or NULL when there are none. */
  private static EulerSketch build(Map<String, Object> c, String type, List<?> values) {
    int level = LadderEulerSketch.DEFAULT_ACCURACY_LEVEL;
    if (c.containsKey("accuracy_level")) {
      Object given = c.get("accuracy_level");
      // NULL, or an array, which is a level that varies by row: both are errors.
      if (!(given instanceof String)) {
        if (given != null && !(given instanceof List)) {
          throw new IllegalArgumentException(c.get("id") + ": bad accuracy_level");
        }
        if (given != null && ((List<?>) given).size() != values.size()) {
          throw new IllegalArgumentException(c.get("id") + ": one accuracy level per row");
        }
        throw new SqlError("invalid_accuracy_level");
      }
      BigInteger wanted = ConformanceRunner.parseSigned((String) given);
      if (wanted.signum() <= 0
          || wanted.compareTo(BigInteger.valueOf(LadderEulerSketch.MAX_ACCURACY_LEVEL)) > 0) {
        throw new SqlError("invalid_accuracy_level");
      }
      level = wanted.intValue();
    }
    LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(level);
    Matcher decimal = DECIMAL_TYPE.matcher(type);
    for (Object v : values) {
      if (v == null) {
        continue; // NULL is skipped
      }
      String text = (String) v;
      switch (type) {
        case "tinyint":
          sketch.addLong(integer(text, 8));
          break;
        case "smallint":
          sketch.addLong(integer(text, 16));
          break;
        case "integer":
          sketch.addLong(integer(text, 32));
          break;
        case "bigint":
          sketch.addLong(integer(text, 64));
          break;
        case "real": {
          double d = ConformanceRunner.parseDouble(text);
          if (!Double.isNaN(d) && (double) (float) d != d) {
            throw new IllegalArgumentException("not a 32-bit float: " + text);
          }
          sketch.add(d);
          break;
        }
        case "double":
          sketch.add(ConformanceRunner.parseDouble(text));
          break;
        default:
          if (!decimal.matches()) {
            throw new IllegalArgumentException(c.get("id") + ": unknown type \"" + type + "\"");
          }
          sketch.addDecimal(decimal(text, Integer.parseInt(decimal.group(1)),
              Integer.parseInt(decimal.group(2))));
      }
    }
    return sketch.isEmpty() ? null : sketch;
  }

  private static long integer(String text, int bits) {
    BigInteger v = ConformanceRunner.parseSigned(text);
    if (v.bitLength() > bits - 1) {
      throw new IllegalArgumentException(text + " does not fit " + bits + " bits");
    }
    return v.longValue();
  }

  /** A decimal(p,s) value: plain digits with exactly s after the point, and at most p in all. */
  static BigDecimal decimal(String text, int precision, int scale) {
    String shape = scale == 0 ? "-?[0-9]+" : "-?[0-9]+\\.[0-9]{" + scale + "}";
    BigDecimal v = new BigDecimal(text);
    if (!text.matches(shape) || v.scale() != scale || v.precision() > precision) {
      throw new IllegalArgumentException(text + " is not a decimal(" + precision + "," + scale + ")");
    }
    return v;
  }

  /**
   * euler_sketch_merge_agg: NULLs are skipped, no sketches give NULL, and the inputs fail to
   * merge when any two of their factors do not divide one another, whatever order they come in.
   */
  private static Object mergeAll(List<?> values) {
    List<EulerSketch> sketches = new ArrayList<>();
    for (Object v : values) {
      if (v != null) {
        sketches.add(decode((String) v));
      }
    }
    Set<Integer> factors = new TreeSet<>();
    for (EulerSketch s : sketches) {
      factors.add(s.scalingFactor());
    }
    for (int a : factors) {
      for (int b : factors) {
        if (a % b != 0 && b % a != 0) {
          throw new SqlError("incompatible_factors");
        }
      }
    }
    EulerSketch merged = null;
    for (EulerSketch s : sketches) {
      if (merged == null) {
        merged = s;
      } else {
        merge(merged, s);
      }
    }
    return merged == null ? null : ConformanceRunner.formatBytes(merged.encode());
  }

  private static EulerSketch decode(String hex) {
    try {
      return EulerSketch.decode(ConformanceRunner.parseBytes(hex));
    } catch (MalformedSketchException e) {
      throw new SqlError("malformed_sketch");
    }
  }

  private static void merge(EulerSketch into, EulerSketch other) {
    try {
      into.merge(other);
    } catch (ArithmeticException e) {
      throw new SqlError(e.getMessage().contains("total") ? "total_overflow" : "count_limit");
    } catch (IllegalArgumentException e) {
      throw new SqlError("incompatible_factors");
    }
  }

  // ------------------------------------------------------------------ the scalar functions

  private static int arity(String function) {
    switch (function) {
      case "euler_sketch_count_between_bounds":
      case "euler_sketch_ab_threshold_test":
        return 3;
      case "euler_sketch_merge":
      case "euler_sketch_quantile":
      case "euler_sketch_quantiles":
      case "euler_sketch_rank_bounds":
      case "euler_sketch_quantile_with_bounds":
      case "euler_sketch_subtract":
      case "euler_sketch_ab_mann_whitney":
        return 2;
      default:
        return 1;
    }
  }

  private static double notNaN(String text) {
    double v = ConformanceRunner.parseDouble(text);
    if (Double.isNaN(v)) {
      throw new SqlError("invalid_value");
    }
    return v;
  }

  private static Object sumOrMean(String function, EulerSketch sketch) {
    try {
      switch (function) {
        case "euler_sketch_sum":
          return ConformanceRunner.optional(sketch.sum());
        case "euler_sketch_mean":
          return ConformanceRunner.optional(sketch.mean());
        case "euler_sketch_sum_with_bounds":
          return ConformanceRunner.withBounds(sketch.sumWithBounds());
        default:
          return ConformanceRunner.withBounds(sketch.meanWithBounds());
      }
    } catch (ArithmeticException e) {
      throw new SqlError("sum_too_large");
    }
  }

  /** The functions the first release added to the original eight. */
  private static Object added(Map<String, Object> c, String function, List<?> args) {
    if (function.equals("euler_sketch_count_between_bounds")) {
      // The one exception to "a NULL argument gives NULL": a NULL threshold is an open side.
      if (args.get(0) == null) {
        return null;
      }
      double low = args.get(1) == null ? Double.NEGATIVE_INFINITY : notNaN((String) args.get(1));
      double high = args.get(2) == null ? Double.POSITIVE_INFINITY : notNaN((String) args.get(2));
      if (low > high) {
        throw new SqlError("invalid_range");
      }
      CountBounds r = decode((String) args.get(0)).countBetweenBounds(low, high);
      return ConformanceRunner.pair(Long.toString(r.lower()), Long.toString(r.upper()));
    }
    if (args.contains(null)) {
      return null;
    }
    switch (function) {
      case "euler_sketch_rank_bounds": {
        double value = notNaN((String) args.get(1));
        Optional<RankBounds> r = decode((String) args.get(0)).rankBounds(value);
        return !r.isPresent() ? null : ConformanceRunner.pair(
            ConformanceRunner.formatDouble(r.get().lower()), ConformanceRunner.formatDouble(r.get().upper()));
      }
      case "euler_sketch_quantile_with_bounds": {
        double q = quantile((String) args.get(1));
        Optional<QuantileWithBounds> r = decode((String) args.get(0)).quantileWithBounds(q);
        if (!r.isPresent()) {
          return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("value", ConformanceRunner.formatDouble(r.get().value()));
        out.put("value_lower", ConformanceRunner.formatDouble(r.get().valueLower()));
        out.put("value_upper", ConformanceRunner.formatDouble(r.get().valueUpper()));
        out.put("rank_lower", ConformanceRunner.formatDouble(r.get().rankLower()));
        out.put("rank_upper", ConformanceRunner.formatDouble(r.get().rankUpper()));
        return out;
      }
      case "euler_sketch_sum":
      case "euler_sketch_mean":
      case "euler_sketch_sum_with_bounds":
      case "euler_sketch_mean_with_bounds":
        return sumOrMean(function, decode((String) args.get(0)));
      case "euler_sketch_subtract": {
        EulerSketch a = decode((String) args.get(0));
        EulerSketch b = decode((String) args.get(1));
        try {
          a.subtract(b);
        } catch (ArithmeticException e) {
          throw new SqlError(e.getMessage().contains("below zero") ? "negative_count" : "count_limit");
        } catch (IllegalArgumentException e) {
          throw new SqlError("incompatible_factors");
        }
        return ConformanceRunner.formatBytes(a.encode());
      }
      case "euler_sketch_ab_mann_whitney":
      case "euler_sketch_ab_threshold_test": {
        EulerSketch a = decode((String) args.get(0));
        EulerSketch b = decode((String) args.get(1));
        if (a.scalingFactor() % b.scalingFactor() != 0 && b.scalingFactor() % a.scalingFactor() != 0) {
          throw new SqlError("incompatible_factors");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        try {
          if (function.equals("euler_sketch_ab_mann_whitney")) {
            Optional<MannWhitneyResult> r = a.mannWhitney(b);
            if (!r.isPresent()) {
              return null;
            }
            out.put("probability", ConformanceRunner.formatDouble(r.get().probability()));
            out.put("probability_lower", ConformanceRunner.formatDouble(r.get().probabilityLower()));
            out.put("probability_upper", ConformanceRunner.formatDouble(r.get().probabilityUpper()));
            out.put("p_value", ConformanceRunner.optional(r.get().pValue()));
          } else {
            Optional<ThresholdTestResult> r = a.thresholdTest(b, notNaN((String) args.get(2)));
            if (!r.isPresent()) {
              return null;
            }
            out.put("share_a", ConformanceRunner.formatDouble(r.get().shareA()));
            out.put("share_b", ConformanceRunner.formatDouble(r.get().shareB()));
            out.put("p_value", ConformanceRunner.optional(r.get().pValue()));
          }
        } catch (ArithmeticException e) {
          throw new SqlError("count_limit");
        }
        return out;
      }
      default:
        throw new IllegalArgumentException(c.get("id") + ": unknown function \"" + function + "\"");
    }
  }

  private static Object scalar(Map<String, Object> c) {
    String function = (String) c.get("function");
    List<?> args = (List<?>) c.get("args");
    int arity = arity(function);
    if (args.size() != arity) {
      throw new IllegalArgumentException(c.get("id") + ": " + function + " takes " + arity);
    }
    switch (function) {
      case "euler_sketch_rank_bounds":
      case "euler_sketch_count_between_bounds":
      case "euler_sketch_quantile_with_bounds":
      case "euler_sketch_sum":
      case "euler_sketch_mean":
      case "euler_sketch_sum_with_bounds":
      case "euler_sketch_mean_with_bounds":
      case "euler_sketch_subtract":
      case "euler_sketch_ab_mann_whitney":
      case "euler_sketch_ab_threshold_test":
        return added(c, function, args);
      default:
    }
    // Every scalar function returns NULL when any argument is NULL, before anything is checked.
    if (args.contains(null)) {
      return null;
    }
    switch (function) {
      case "euler_sketch_merge": {
        EulerSketch a = decode((String) args.get(0));
        merge(a, decode((String) args.get(1)));
        return ConformanceRunner.formatBytes(a.encode());
      }
      case "euler_sketch_quantile": {
        double q = quantile((String) args.get(1));
        return value(decode((String) args.get(0)), q);
      }
      case "euler_sketch_quantiles": {
        List<?> qs = (List<?>) args.get(1);
        for (Object q : qs) {
          if (q != null) {
            quantile((String) q); // one invalid q fails the whole call
          }
        }
        EulerSketch sketch = decode((String) args.get(0));
        List<Object> out = new ArrayList<>();
        for (Object q : qs) {
          out.add(q == null ? null : value(sketch, quantile((String) q)));
        }
        return out;
      }
      case "euler_sketch_count":
        return Long.toString(decode((String) args.get(0)).count());
      case "euler_sketch_accuracy":
        return ConformanceRunner.formatDouble(decode((String) args.get(0)).relativeAccuracy());
      case "euler_sketch_accuracy_level": {
        OptionalInt level = decode((String) args.get(0)).accuracyLevel();
        return level.isPresent() ? Integer.toString(level.getAsInt()) : null;
      }
      case "euler_sketch_to_text":
        return decode((String) args.get(0)).toText();
      case "euler_sketch_from_text":
        try {
          return ConformanceRunner.formatBytes(EulerSketch.fromText((String) args.get(0)).encode());
        } catch (MalformedSketchException e) {
          throw new SqlError("malformed_sketch");
        }
      default:
        throw new IllegalArgumentException(c.get("id") + ": unknown function \"" + function + "\"");
    }
  }

  private static double quantile(String text) {
    double q = ConformanceRunner.parseDouble(text);
    if (!(q >= 0.0 && q <= 1.0)) {
      throw new SqlError("invalid_quantile");
    }
    return q;
  }

  private static Object value(EulerSketch sketch, double q) {
    OptionalDouble v = sketch.quantile(q);
    return v.isPresent() ? ConformanceRunner.formatDouble(v.getAsDouble()) : null;
  }

  // ------------------------------------------------------------------ running files

  /** Checks one case's shape and its expectation against the model. */
  static void check(String fileStem, Map<String, Object> c) {
    String id = String.valueOf(c.get("id"));
    if (!id.startsWith(fileStem + "/") || !(c.get("note") instanceof String)) {
      throw new AssertionError(id + ": needs a note and an id starting with \"" + fileStem + "/\"");
    }
    Set<String> required = new HashSet<>(Arrays.asList("id", "op", "note", "function", "expect"));
    Set<String> allowed = new HashSet<>(required);
    if ("aggregate".equals(c.get("op"))) {
      required.addAll(Arrays.asList("type", "values"));
      allowed.addAll(Arrays.asList("type", "values", "accuracy_level", "q", "q_rows"));
    } else if ("scalar".equals(c.get("op"))) {
      required.add("args");
      allowed.add("args");
    } else {
      throw new AssertionError(id + ": unknown op \"" + c.get("op") + "\"");
    }
    if (!c.keySet().containsAll(required) || !allowed.containsAll(c.keySet())) {
      throw new AssertionError(id + ": keys " + c.keySet() + " do not fit " + allowed);
    }
    Object expect = c.get("expect");
    if (!(expect instanceof Map) || ((Map<?, ?>) expect).size() != 1
        || !(((Map<?, ?>) expect).containsKey("result") || ((Map<?, ?>) expect).containsKey("error"))) {
      throw new AssertionError(id + ": \"expect\" must hold a result or an error");
    }
    Map<String, Object> actual = evaluate(c);
    if (!actual.equals(expect)) {
      throw new AssertionError(id + "\n  expected: " + expect + "\n  actual:   " + actual);
    }
  }

  /** Runs every case of every {@code *.json} file in a directory and returns the case count. */
  static int runDirectory(Path dir) throws IOException {
    List<Path> files;
    try (Stream<Path> s = Files.list(dir)) {
      files = s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted()
          .collect(Collectors.toList());
    }
    if (files.isEmpty()) {
      throw new AssertionError("no case files in " + dir);
    }
    Set<String> ids = new HashSet<>();
    int count = 0;
    for (Path file : files) {
      String name = file.getFileName().toString();
      String stem = name.substring(0, name.length() - ".json".length());
      @SuppressWarnings("unchecked")
      Map<String, Object> envelope =
          (Map<String, Object>) Json.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
      if (!envelope.keySet().equals(new HashSet<>(Arrays.asList("suite", "format", "sketch_version", "cases")))
          || !SUITE.equals(envelope.get("suite"))
          || !Long.valueOf(FORMAT).equals(envelope.get("format"))
          || !Long.valueOf(SKETCH_VERSION).equals(envelope.get("sketch_version"))) {
        throw new AssertionError(name + ": unknown envelope, format or sketch version");
      }
      for (Object o : (List<?>) envelope.get("cases")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) o;
        check(stem, c);
        if (!ids.add((String) c.get("id"))) {
          throw new AssertionError("duplicate case id " + c.get("id"));
        }
        count++;
      }
    }
    return count;
  }
}
