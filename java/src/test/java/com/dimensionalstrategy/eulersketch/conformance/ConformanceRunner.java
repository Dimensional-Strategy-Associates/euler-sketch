package com.dimensionalstrategy.eulersketch.conformance;

import com.dimensionalstrategy.eulersketch.CountBounds;
import com.dimensionalstrategy.eulersketch.DoubleConversion;
import com.dimensionalstrategy.eulersketch.Erfc;
import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import com.dimensionalstrategy.eulersketch.MalformedSketchException;
import com.dimensionalstrategy.eulersketch.MannWhitneyResult;
import com.dimensionalstrategy.eulersketch.QuantileWithBounds;
import com.dimensionalstrategy.eulersketch.RankBounds;
import com.dimensionalstrategy.eulersketch.ThresholdTestResult;
import com.dimensionalstrategy.eulersketch.ValueWithBounds;
import java.io.IOException;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Runs conformance case files against the Java reference, following the runner contract in
 * docs/CONFORMANCE.md. It uses only the library's public API, as a port's runner would.
 *
 * <p>{@link #evaluate} computes the {@code expect} object of a case. The generator uses it to
 * fill expectations in, and the runner uses it to check them, so the two cannot drift apart.
 */
final class ConformanceRunner {
  static final String SUITE = "eulersketch-conformance";
  static final long FORMAT = 3;
  static final long SKETCH_VERSION = 1;

  private static final Map<String, Set<String>> INPUT_KEYS = new LinkedHashMap<>();
  private static final Map<String, Set<String>> RESULT_KEYS = new LinkedHashMap<>();

  static {
    INPUT_KEYS.put("build", setOf("m", "values"));
    INPUT_KEYS.put("decode", setOf("sketch"));
    INPUT_KEYS.put("query", setOf("sketch", "quantiles"));
    INPUT_KEYS.put("merge", setOf("a", "b"));
    INPUT_KEYS.put("choose_m", setOf("accuracy"));
    INPUT_KEYS.put("to_text", setOf("sketch"));
    INPUT_KEYS.put("from_text", setOf("text"));
    INPUT_KEYS.put("level_to_m", setOf("accuracy_level"));
    INPUT_KEYS.put("level_of", setOf("sketch"));
    INPUT_KEYS.put("choose_level", setOf("accuracy"));
    INPUT_KEYS.put("convert_integer", setOf("integer"));
    INPUT_KEYS.put("convert_decimal", setOf("unscaled", "scale"));
    INPUT_KEYS.put("log", setOf("x"));
    INPUT_KEYS.put("exp", setOf("x"));
    INPUT_KEYS.put("erfc", setOf("x"));
    INPUT_KEYS.put("rank_bounds", setOf("sketch", "values"));
    INPUT_KEYS.put("count_between_bounds", setOf("sketch", "ranges"));
    INPUT_KEYS.put("quantile_with_bounds", setOf("sketch", "quantiles"));
    INPUT_KEYS.put("sum", setOf("sketch"));
    INPUT_KEYS.put("mean", setOf("sketch"));
    INPUT_KEYS.put("sum_with_bounds", setOf("sketch"));
    INPUT_KEYS.put("mean_with_bounds", setOf("sketch"));
    INPUT_KEYS.put("subtract", setOf("a", "b"));
    INPUT_KEYS.put("mann_whitney", setOf("a", "b"));
    INPUT_KEYS.put("threshold_test", setOf("a", "b", "threshold"));
    RESULT_KEYS.put("build", setOf("sketch"));
    RESULT_KEYS.put("decode", setOf("canonical"));
    RESULT_KEYS.put("query", setOf("count", "accuracy", "values"));
    RESULT_KEYS.put("merge", setOf("sketch"));
    RESULT_KEYS.put("choose_m", setOf("m"));
    RESULT_KEYS.put("to_text", setOf("text"));
    RESULT_KEYS.put("from_text", setOf("canonical"));
    RESULT_KEYS.put("level_to_m", setOf("m", "accuracy"));
    RESULT_KEYS.put("level_of", setOf("accuracy_level"));
    RESULT_KEYS.put("choose_level", setOf("accuracy_level"));
    RESULT_KEYS.put("convert_integer", setOf("double"));
    RESULT_KEYS.put("convert_decimal", setOf("double"));
    RESULT_KEYS.put("log", setOf("y"));
    RESULT_KEYS.put("exp", setOf("y"));
    RESULT_KEYS.put("erfc", setOf("y"));
    RESULT_KEYS.put("rank_bounds", setOf("bounds"));
    RESULT_KEYS.put("count_between_bounds", setOf("counts"));
    RESULT_KEYS.put("quantile_with_bounds", setOf("results"));
    RESULT_KEYS.put("sum", setOf("sum"));
    RESULT_KEYS.put("mean", setOf("mean"));
    RESULT_KEYS.put("sum_with_bounds", setOf("result"));
    RESULT_KEYS.put("mean_with_bounds", setOf("result"));
    RESULT_KEYS.put("subtract", setOf("sketch"));
    RESULT_KEYS.put("mann_whitney", setOf("result"));
    RESULT_KEYS.put("threshold_test", setOf("result"));
  }

  private ConformanceRunner() {}

  /** Java 8 has no {@code Set.of}. */
  private static Set<String> setOf(String... items) {
    return new HashSet<>(Arrays.asList(items));
  }

  // ------------------------------------------------------------------ value encodings

  /** Parses a double in the suite's spelling and insists on the canonical form. */
  static double parseDouble(String text) {
    switch (text) {
      case "NaN":
        return Double.NaN;
      case "Infinity":
        return Double.POSITIVE_INFINITY;
      case "-Infinity":
        return Double.NEGATIVE_INFINITY;
      default:
        double d = Double.parseDouble(text);
        if (!formatDouble(d).equals(text)) {
          throw new IllegalArgumentException("not a canonical hex float: " + text);
        }
        return d;
    }
  }

  static String formatDouble(double d) {
    return Double.toHexString(d);
  }

  /** Parses an unsigned decimal integer with no sign and no leading zeros. */
  static long parseInteger(String text) {
    if (!text.matches("0|[1-9][0-9]*")) {
      throw new IllegalArgumentException("not a canonical integer: " + text);
    }
    return Long.parseLong(text);
  }

  /** Parses a decimal integer that may carry a minus sign, with no leading zeros and no -0. */
  static BigInteger parseSigned(String text) {
    if (!text.matches("0|-?[1-9][0-9]*")) {
      throw new IllegalArgumentException("not a canonical signed integer: " + text);
    }
    return new BigInteger(text);
  }

  /** A finite double as a hex float, or null for an infinity, which a sketch would skip. */
  private static String finiteOrNull(double d) {
    return Double.isInfinite(d) ? null : formatDouble(d);
  }

  /** The argument and result of a math vector must both be finite. */
  private static double finite(Map<String, Object> c, double d) {
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      throw new IllegalArgumentException(c.get("id") + ": math vectors must be finite");
    }
    return d;
  }

  static byte[] parseBytes(String hex) {
    if (!hex.matches("[0-9a-f]{2}( [0-9a-f]{2})*")) {
      throw new IllegalArgumentException("not lowercase spaced hex: " + hex);
    }
    String[] parts = hex.split(" ");
    byte[] out = new byte[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = (byte) Integer.parseInt(parts[i], 16);
    }
    return out;
  }

  static String formatBytes(byte[] bytes) {
    StringBuilder out = new StringBuilder(bytes.length * 3);
    for (int i = 0; i < bytes.length; i++) {
      if (i > 0) {
        out.append(' ');
      }
      out.append(Character.forDigit((bytes[i] >> 4) & 0xF, 16));
      out.append(Character.forDigit(bytes[i] & 0xF, 16));
    }
    return out.toString();
  }

  // ------------------------------------------------------------------ evaluating one case

  private static Map<String, Object> error(String code) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("error", code);
    return out;
  }

  private static Map<String, Object> result(String key, Object value) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put(key, value);
    return out;
  }

  private static String string(Map<String, Object> c, String key) {
    Object v = c.get(key);
    if (!(v instanceof String)) {
      throw new IllegalArgumentException(c.get("id") + ": \"" + key + "\" must be a string");
    }
    return (String) v;
  }

  private static List<?> list(Map<String, Object> c, String key) {
    Object v = c.get(key);
    if (!(v instanceof List)) {
      throw new IllegalArgumentException(c.get("id") + ": \"" + key + "\" must be an array");
    }
    return (List<?>) v;
  }

  /** Runs a case's operation and returns what its {@code expect} object should be. */
  static Map<String, Object> evaluate(Map<String, Object> c) {
    String op = string(c, "op");
    switch (op) {
      case "build": {
        EulerSketch sketch = new EulerSketch(Math.toIntExact(parseInteger(string(c, "m"))));
        for (Object v : list(c, "values")) {
          if (v instanceof String) {
            sketch.add(parseDouble((String) v));
          } else {
            Map<?, ?> repeat = (Map<?, ?>) v;
            if (!repeat.keySet().equals(setOf("value", "times"))) {
              throw new IllegalArgumentException(c.get("id") + ": bad repeat object " + repeat);
            }
            sketch.add(
                parseDouble((String) repeat.get("value")),
                parseInteger((String) repeat.get("times")));
          }
        }
        return result("sketch", formatBytes(sketch.encode()));
      }
      case "decode": {
        try {
          EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
          return result("canonical", formatBytes(sketch.encode()));
        } catch (MalformedSketchException e) {
          return error(e.reason().code());
        }
      }
      case "query": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        List<Object> values = new ArrayList<>();
        try {
          for (Object q : list(c, "quantiles")) {
            OptionalDouble v = sketch.quantile(parseDouble((String) q));
            values.add(v.isPresent() ? formatDouble(v.getAsDouble()) : null);
          }
        } catch (IllegalArgumentException e) {
          return error("invalid_quantile");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", Long.toString(sketch.count()));
        out.put("accuracy", formatDouble(sketch.relativeAccuracy()));
        out.put("values", values);
        return out;
      }
      case "merge": {
        EulerSketch a = EulerSketch.decode(parseBytes(string(c, "a")));
        EulerSketch b = EulerSketch.decode(parseBytes(string(c, "b")));
        Map<String, Object> ab = merge(a, b);
        Map<String, Object> ba = merge(b, a);
        if (!ab.equals(ba)) {
          throw new AssertionError(c.get("id") + ": merge is not commutative: " + ab + " vs " + ba);
        }
        return ab;
      }
      case "choose_m": {
        try {
          int m = EulerSketch.scalingFactorFor(parseDouble(string(c, "accuracy")));
          return result("m", Integer.toString(m));
        } catch (IllegalArgumentException e) {
          return error("invalid_accuracy");
        }
      }
      case "to_text": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        return result("text", sketch.toText());
      }
      case "from_text": {
        try {
          EulerSketch sketch = EulerSketch.fromText(string(c, "text"));
          return result("canonical", formatBytes(sketch.encode()));
        } catch (MalformedSketchException e) {
          return error(e.reason().code());
        }
      }
      case "level_to_m": {
        BigInteger level = parseSigned(string(c, "accuracy_level"));
        if (level.bitLength() > 31) {
          return error("invalid_accuracy_level");
        }
        try {
          Map<String, Object> out = new LinkedHashMap<>();
          out.put("m", Integer.toString(LadderEulerSketch.scalingFactorOfLevel(level.intValue())));
          out.put("accuracy", formatDouble(LadderEulerSketch.accuracyOfLevel(level.intValue())));
          // The ladder class must agree with the two conversions.
          LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(level.intValue());
          if (!out.get("m").equals(Integer.toString(sketch.scalingFactor()))
              || !out.get("accuracy").equals(formatDouble(sketch.relativeAccuracy()))) {
            throw new AssertionError(c.get("id") + ": the ladder class disagrees with " + out);
          }
          return out;
        } catch (IllegalArgumentException e) {
          return error("invalid_accuracy_level");
        }
      }
      case "level_of": {
        OptionalInt level =
            EulerSketch.decode(parseBytes(string(c, "sketch"))).accuracyLevel();
        return result("accuracy_level", level.isPresent() ? Integer.toString(level.getAsInt()) : null);
      }
      case "choose_level": {
        try {
          int level = LadderEulerSketch.accuracyLevelFor(parseDouble(string(c, "accuracy")));
          return result("accuracy_level", Integer.toString(level));
        } catch (IllegalArgumentException e) {
          return error("invalid_accuracy");
        }
      }
      case "convert_integer": {
        BigInteger value = parseSigned(string(c, "integer"));
        if (value.bitLength() > 63) {
          throw new IllegalArgumentException(c.get("id") + ": integer does not fit 64 bits");
        }
        return result("double", finiteOrNull(DoubleConversion.ofLong(value.longValue())));
      }
      case "convert_decimal": {
        BigInteger unscaled = parseSigned(string(c, "unscaled"));
        BigInteger scale = parseSigned(string(c, "scale"));
        if (scale.bitLength() > 31) {
          throw new IllegalArgumentException(c.get("id") + ": scale does not fit 32 bits");
        }
        return result("double", finiteOrNull(DoubleConversion.ofDecimal(unscaled, scale.intValue())));
      }
      case "log":
        return result("y",
            formatDouble(finite(c, StrictMath.log(finite(c, parseDouble(string(c, "x")))))));
      case "exp":
        return result("y",
            formatDouble(finite(c, StrictMath.exp(finite(c, parseDouble(string(c, "x")))))));
      case "erfc": {
        double x = finite(c, parseDouble(string(c, "x")));
        if (x < 0.0) {
          throw new IllegalArgumentException(c.get("id") + ": erfc vectors must not be negative");
        }
        return result("y", formatDouble(finite(c, Erfc.erfc(x))));
      }
      case "rank_bounds": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        List<Object> bounds = new ArrayList<>();
        try {
          for (Object v : list(c, "values")) {
            Optional<RankBounds> r = sketch.rankBounds(parseDouble((String) v));
            bounds.add(r.isPresent() ? pair(formatDouble(r.get().lower()), formatDouble(r.get().upper())) : null);
          }
        } catch (IllegalArgumentException e) {
          return error("invalid_value");
        }
        return result("bounds", bounds);
      }
      case "count_between_bounds": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        List<Object> counts = new ArrayList<>();
        for (Object o : list(c, "ranges")) {
          Map<?, ?> range = (Map<?, ?>) o;
          if (!range.keySet().equals(setOf("low", "high"))) {
            throw new IllegalArgumentException(c.get("id") + ": bad range object " + range);
          }
          double low = parseDouble((String) range.get("low"));
          double high = parseDouble((String) range.get("high"));
          try {
            CountBounds r = sketch.countBetweenBounds(low, high);
            counts.add(pair(Long.toString(r.lower()), Long.toString(r.upper())));
          } catch (IllegalArgumentException e) {
            return error(Double.isNaN(low) || Double.isNaN(high) ? "invalid_value" : "invalid_range");
          }
        }
        return result("counts", counts);
      }
      case "quantile_with_bounds": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        List<Object> results = new ArrayList<>();
        try {
          for (Object q : list(c, "quantiles")) {
            double quantile = parseDouble((String) q);
            Optional<QuantileWithBounds> r = sketch.quantileWithBounds(quantile);
            if (!r.isPresent()) {
              results.add(null);
              continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("value", formatDouble(r.get().value()));
            one.put("value_lower", formatDouble(r.get().valueLower()));
            one.put("value_upper", formatDouble(r.get().valueUpper()));
            one.put("rank_lower", formatDouble(r.get().rankLower()));
            one.put("rank_upper", formatDouble(r.get().rankUpper()));
            results.add(one);
            // The value must be the plain quantile, bit for bit.
            double plain = sketch.quantile(quantile).getAsDouble();
            if (Double.doubleToRawLongBits(plain) != Double.doubleToRawLongBits(r.get().value())) {
              throw new AssertionError(c.get("id") + ": quantileWithBounds disagrees with quantile");
            }
          }
        } catch (IllegalArgumentException e) {
          return error("invalid_quantile");
        }
        return result("results", results);
      }
      case "sum": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        try {
          OptionalDouble v = sketch.sum();
          return result("sum", v.isPresent() ? formatDouble(v.getAsDouble()) : null);
        } catch (ArithmeticException e) {
          return error("sum_too_large");
        }
      }
      case "mean": {
        OptionalDouble v = EulerSketch.decode(parseBytes(string(c, "sketch"))).mean();
        return result("mean", v.isPresent() ? formatDouble(v.getAsDouble()) : null);
      }
      case "sum_with_bounds": {
        EulerSketch sketch = EulerSketch.decode(parseBytes(string(c, "sketch")));
        try {
          return result("result", withBounds(sketch.sumWithBounds()));
        } catch (ArithmeticException e) {
          return error("sum_too_large");
        }
      }
      case "mean_with_bounds":
        return result("result",
            withBounds(EulerSketch.decode(parseBytes(string(c, "sketch"))).meanWithBounds()));
      case "subtract": {
        EulerSketch a = EulerSketch.decode(parseBytes(string(c, "a")));
        EulerSketch b = EulerSketch.decode(parseBytes(string(c, "b")));
        try {
          a.subtract(b);
        } catch (ArithmeticException e) {
          return error(e.getMessage().contains("below zero") ? "negative_count" : "count_limit");
        } catch (IllegalArgumentException e) {
          return error("incompatible_factors");
        }
        return result("sketch", formatBytes(a.encode()));
      }
      case "mann_whitney": {
        EulerSketch a = EulerSketch.decode(parseBytes(string(c, "a")));
        EulerSketch b = EulerSketch.decode(parseBytes(string(c, "b")));
        Optional<MannWhitneyResult> r;
        try {
          r = a.mannWhitney(b);
        } catch (ArithmeticException e) {
          return error("count_limit");
        } catch (IllegalArgumentException e) {
          return error("incompatible_factors");
        }
        if (!r.isPresent()) {
          return result("result", null);
        }
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("probability", formatDouble(r.get().probability()));
        one.put("probability_lower", formatDouble(r.get().probabilityLower()));
        one.put("probability_upper", formatDouble(r.get().probabilityUpper()));
        one.put("p_value", optional(r.get().pValue()));
        return result("result", one);
      }
      case "threshold_test": {
        EulerSketch a = EulerSketch.decode(parseBytes(string(c, "a")));
        EulerSketch b = EulerSketch.decode(parseBytes(string(c, "b")));
        double threshold = parseDouble(string(c, "threshold"));
        Optional<ThresholdTestResult> r;
        try {
          r = a.thresholdTest(b, threshold);
        } catch (ArithmeticException e) {
          return error("count_limit");
        } catch (IllegalArgumentException e) {
          boolean factors = a.scalingFactor() % b.scalingFactor() != 0
              && b.scalingFactor() % a.scalingFactor() != 0;
          return error(factors ? "incompatible_factors" : "invalid_value");
        }
        if (!r.isPresent()) {
          return result("result", null);
        }
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("share_a", formatDouble(r.get().shareA()));
        one.put("share_b", formatDouble(r.get().shareB()));
        one.put("p_value", optional(r.get().pValue()));
        return result("result", one);
      }
      default:
        throw new IllegalArgumentException(c.get("id") + ": unknown op \"" + op + "\"");
    }
  }

  private static Map<String, Object> pair(String lower, String upper) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("lower", lower);
    out.put("upper", upper);
    return out;
  }

  private static String optional(OptionalDouble d) {
    return d.isPresent() ? formatDouble(d.getAsDouble()) : null;
  }

  private static Map<String, Object> withBounds(Optional<ValueWithBounds> r) {
    if (!r.isPresent()) {
      return null;
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("value", formatDouble(r.get().value()));
    out.put("lower", formatDouble(r.get().lower()));
    out.put("upper", formatDouble(r.get().upper()));
    return out;
  }

  private static Map<String, Object> merge(EulerSketch into, EulerSketch other) {
    EulerSketch target = into.copy();
    try {
      target.merge(other);
    } catch (ArithmeticException e) {
      return error(e.getMessage().contains("total") ? "total_overflow" : "count_limit");
    } catch (IllegalArgumentException e) {
      return error("incompatible_factors");
    }
    return result("sketch", formatBytes(target.encode()));
  }

  // ------------------------------------------------------------------ running files

  /** Checks one case, including its shape and the implicit round trip of canonical sketches. */
  static void check(String fileStem, Map<String, Object> c) {
    String id = string(c, "id");
    String op = string(c, "op");
    string(c, "note");
    if (!id.startsWith(fileStem + "/")) {
      throw new AssertionError(id + ": id must start with \"" + fileStem + "/\"");
    }
    Set<String> inputs = INPUT_KEYS.get(op);
    if (inputs == null) {
      throw new AssertionError(id + ": unknown op \"" + op + "\"");
    }
    Set<String> allowed = new HashSet<>(Arrays.asList("id", "op", "note", "expect"));
    allowed.addAll(inputs);
    if (!c.keySet().equals(allowed)) {
      throw new AssertionError(id + ": keys " + c.keySet() + " are not exactly " + allowed);
    }
    if (!(c.get("expect") instanceof Map)) {
      throw new AssertionError(id + ": \"expect\" must be an object");
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> expect = (Map<String, Object>) c.get("expect");
    if (!expect.keySet().equals(setOf("error")) && !expect.keySet().equals(RESULT_KEYS.get(op))) {
      throw new AssertionError(id + ": unexpected \"expect\" keys " + expect.keySet());
    }

    Map<String, Object> actual = evaluate(c);
    if (!actual.equals(expect)) {
      throw new AssertionError(id + "\n  expected: " + expect + "\n  actual:   " + actual);
    }

    // Every canonical sketch in the suite must decode and re-encode to the same bytes.
    List<String> canonical = new ArrayList<>();
    for (String key : new String[] {"sketch", "canonical"}) {
      if (expect.get(key) != null) {
        canonical.add((String) expect.get(key));
      }
    }
    if (!fileStem.equals("accept") && !fileStem.equals("reject")) {
      for (String key : new String[] {"sketch", "a", "b"}) {
        if (c.get(key) != null) {
          canonical.add((String) c.get(key));
        }
      }
    }
    for (String hex : canonical) {
      String again = formatBytes(EulerSketch.decode(parseBytes(hex)).encode());
      if (!again.equals(hex)) {
        throw new AssertionError(id + ": round trip changed " + hex + " to " + again);
      }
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
      if (!envelope.keySet().equals(setOf("suite", "format", "sketch_version", "cases"))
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
