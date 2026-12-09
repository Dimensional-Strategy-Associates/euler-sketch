package com.dimensionalstrategy.eulersketch.trino;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Runs the engine suite in {@code conformance/v1/engine/} through Trino SQL, as
 * docs/CONFORMANCE.md asks of every engine: each case is a real query, every result is compared
 * bit for bit, and nothing is skipped beyond the one allowance the contract names for Trino.
 *
 * <p>Each aggregate case runs four ways: over its rows in order, in reverse order, spread over
 * the cluster's workers so that partial sketches cross the network before they merge, and once
 * per group under a GROUP BY. Each scalar case runs twice: with its arguments as literals, which
 * Trino may evaluate while planning, and as the columns of a row.
 *
 * <p>The files are read with Jackson, which Trino's test kit brings.
 */
class EngineConformanceTest {
  /** Maven runs tests from the trino/ module directory. */
  private static final Path ENGINE_DIR = Paths.get("..", "conformance", "v1", "engine");
  private static final Pattern DECIMAL = Pattern.compile("decimal\\((\\d+),(\\d+)\\)");

  @Test
  void trinoPassesEveryEngineCase() throws IOException {
    List<Path> files;
    try (Stream<Path> s = Files.list(ENGINE_DIR)) {
      files = s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted()
          .collect(Collectors.toList());
    }
    assertTrue(!files.isEmpty(), "no case files in " + ENGINE_DIR);
    Set<String> ids = new HashSet<>();
    int count = 0;
    List<String> leftOut = new ArrayList<>();
    for (Path file : files) {
      Map<?, ?> envelope = new ObjectMapper().readValue(file.toFile(), Map.class);
      assertEquals(new HashSet<>(Arrays.asList("suite", "format", "sketch_version", "cases")),
          envelope.keySet(), file.toString());
      assertEquals("eulersketch-engine-conformance", envelope.get("suite"));
      assertEquals(2, envelope.get("format"));
      assertEquals(1, envelope.get("sketch_version"));
      for (Object o : (List<?>) envelope.get("cases")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) o;
        String id = (String) c.get("id");
        assertTrue(ids.add(id), "duplicate case id " + id);
        Map<?, ?> expect = (Map<?, ?>) c.get("expect");
        assertEquals(1, expect.size(), id);
        if ("aggregate".equals(c.get("op"))) {
          assertEquals(keys(c, "type", "values", "accuracy_level", "q", "q_rows"), c.keySet(), id);
          if (isAgreeingColumn(c)) {
            leftOut.add(id);
            continue;
          }
          runAggregate(id, c, expect);
        } else if ("scalar".equals(c.get("op"))) {
          assertEquals(keys(c, "args"), c.keySet(), id);
          runScalar(id, c, expect);
        } else {
          fail(id + ": unknown op " + c.get("op"));
        }
        count++;
      }
    }
    System.out.println("conformance: " + count + " engine cases passed on Trino "
        + TrinoTestCluster.version() + "; left out " + leftOut.size()
        + " that need an engine to tell a constant from a column: " + leftOut);
    assertTrue(count > 0);
    assertEquals(
        Arrays.asList("aggregate/agg-error-level-column", "aggregate/percentile-error-q-column",
            "aggregate/percentiles-error-array-column"),
        leftOut, "the cases left out are not the ones the contract allows");
  }

  /**
   * The contract's allowance for an engine that cannot tell a constant from a column: a level
   * or a q read from a column whose rows all agree. Trino accepts it, and EulerSketchTrinoTest
   * pins what it returns.
   */
  private static boolean isAgreeingColumn(Map<String, Object> c) {
    Object level = c.get("accuracy_level");
    Object q = c.get("q_rows");
    return level instanceof List && new HashSet<Object>((List<?>) level).size() == 1
        || q instanceof List && new HashSet<Object>((List<?>) q).size() == 1;
  }

  /** The keys a case may have: the common ones, and those listed that it does have. */
  private static Set<String> keys(Map<String, Object> c, String... own) {
    Set<String> out = new HashSet<>(Arrays.asList("id", "op", "note", "function", "expect"));
    for (String k : own) {
      if (c.containsKey(k) || !Arrays.asList("accuracy_level", "q", "q_rows").contains(k)) {
        out.add(k);
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ aggregates

  private void runAggregate(String id, Map<String, Object> c, Map<?, ?> expect) {
    String function = (String) c.get("function");
    String type = sqlType((String) c.get("type"));
    List<?> values = (List<?>) c.get("values");
    boolean hasLevel = c.containsKey("accuracy_level");
    Object level = c.get("accuracy_level");

    // The one-call percentiles take q, or an array of q, between the value and the level.
    boolean percentile = function.startsWith("euler_approx_percentile");
    boolean several = function.equals("euler_approx_percentiles");
    assertEquals(percentile, c.containsKey("q") != c.containsKey("q_rows"), id);
    List<?> qRows = (List<?>) c.get("q_rows");
    String qType = several ? "array(double)" : "double";
    List<String> rows = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      String rowLevel = level instanceof List ? (String) ((List<?>) level).get(i) : "NULL";
      String rowQ = qRows == null ? "CAST(NULL AS " + qType + ")"
          : several ? arrayLiteral(qRows.get(i)) : doubleLiteral(parseDouble((String) qRows.get(i)));
      rows.add("(" + i + ", " + literal(type, values.get(i)) + ", CAST(" + rowLevel + " AS integer), "
          + rowQ + ")");
    }
    List<String> reversed = new ArrayList<>(rows);
    Collections.reverse(reversed);

    // Each way of writing q, then each way of writing the level.
    List<String> starts = new ArrayList<>();
    if (!percentile) {
      starts.add(function + "(v");
    } else if (qRows != null) {
      starts.add(function + "(v, q");
    } else if (c.get("q") == null) {
      starts.add(function + "(v, NULL");
      starts.add(function + "(v, CAST(NULL AS " + qType + ")");
    } else {
      starts.add(function + "(v, "
          + (several ? arrayLiteral(c.get("q")) : doubleLiteral(parseDouble((String) c.get("q")))));
    }
    List<String> calls = new ArrayList<>();
    for (String start : starts) {
      if (!hasLevel) {
        calls.add(start + ")");
      } else if (level == null) {
        calls.add(start + ", NULL)");
        calls.add(start + ", CAST(NULL AS integer))");
      } else if (level instanceof List) {
        calls.add(start + ", lvl)");
      } else {
        calls.add(start + ", " + level + ")");
      }
    }
    String resultKind = several ? "doubles" : percentile ? "double" : "sketch";

    String table = table(type, qType, rows);
    for (String call : calls) {
      List<String> layouts = Arrays.asList(
          "SELECT " + call + " FROM " + table,
          "SELECT " + call + " FROM " + table(type, qType, reversed),
          // Each row joins exactly one of the 25 nations, and the join runs on every worker.
          "SELECT " + call + " FROM " + table + " JOIN tpch.tiny.nation n ON n.nationkey = t.i % 25",
          "SELECT " + call + " FROM " + table + " CROSS JOIN (VALUES 1, 2, 3) g(g) GROUP BY g");
      for (int layout = 0; layout < layouts.size(); layout++) {
        check(id + " [" + call + ", layout " + layout + "]", expect, layouts.get(layout), resultKind,
            // A GROUP BY over no rows has no groups, so that layout returns nothing to compare.
            layout == 3 ? (rows.isEmpty() ? 0 : 3) : 1);
      }
    }
  }

  /** The case's rows as a table t(i, v, lvl, q); one that keeps its column types when empty. */
  private static String table(String type, String qType, List<String> rows) {
    if (rows.isEmpty()) {
      return "(SELECT * FROM (VALUES (0, CAST(NULL AS " + type + "), CAST(NULL AS integer), CAST(NULL AS "
          + qType + "))) AS e(i, v, lvl, q) WHERE i < 0) AS t";
    }
    return "(VALUES " + String.join(", ", rows) + ") AS t(i, v, lvl, q)";
  }

  /** An array of q as SQL, of type array(double) whatever it holds. */
  private static String arrayLiteral(Object array) {
    List<String> qs = new ArrayList<>();
    for (Object q : (List<?>) array) {
      qs.add(q == null ? "CAST(NULL AS double)" : doubleLiteral(parseDouble((String) q)));
    }
    return qs.isEmpty() ? "CAST(ARRAY[] AS array(double))" : "ARRAY[" + String.join(", ", qs) + "]";
  }

  /** The kinds of a scalar function's arguments, and then of its result. */
  private static String[] signature(String kind) {
    switch (kind) {
      case "merge": return new String[] {"sketch", "sketch", "sketch"};
      case "subtract": return new String[] {"sketch", "sketch", "sketch"};
      case "quantile": return new String[] {"sketch", "double", "double"};
      case "quantiles": return new String[] {"sketch", "doubles", "doubles"};
      case "count": return new String[] {"sketch", "bigint"};
      case "accuracy": return new String[] {"sketch", "double"};
      case "sum": return new String[] {"sketch", "double"};
      case "mean": return new String[] {"sketch", "double"};
      case "accuracy_level": return new String[] {"sketch", "integer"};
      case "to_text": return new String[] {"sketch", "text"};
      case "from_text": return new String[] {"text", "sketch"};
      case "rank_bounds": return new String[] {"sketch", "double", "row:lower,upper"};
      case "count_between_bounds": return new String[] {"sketch", "double", "double", "bigints:lower,upper"};
      case "quantile_with_bounds":
        return new String[] {"sketch", "double", "row:value,value_lower,value_upper,rank_lower,rank_upper"};
      case "sum_with_bounds": return new String[] {"sketch", "row:value,lower,upper"};
      case "mean_with_bounds": return new String[] {"sketch", "row:value,lower,upper"};
      case "ab_mann_whitney":
        return new String[] {"sketch", "sketch", "row:probability,probability_lower,probability_upper,p_value"};
      case "ab_threshold_test":
        return new String[] {"sketch", "sketch", "double", "row:share_a,share_b,p_value"};
      default:
        throw new AssertionError("unknown function euler_sketch_" + kind);
    }
  }

  private static String sqlType(String type) {
    switch (type) {
      case "tinyint":
      case "smallint":
      case "integer":
      case "bigint":
      case "real":
      case "double":
        return type;
      case "sketch":
        return "varbinary";
      default:
        assertTrue(DECIMAL.matcher(type).matches(), "unknown type " + type);
        return type;
    }
  }

  /** One value as a SQL expression of exactly the column's type, with no rounding on the way. */
  private static String literal(String type, Object v) {
    if (v == null) {
      return "CAST(NULL AS " + type + ")";
    }
    String text = (String) v;
    switch (type) {
      case "tinyint":
      case "smallint":
      case "integer":
      case "bigint":
        return type.toUpperCase() + " '" + Long.parseLong(text) + "'";
      case "real":
        return realLiteral((float) parseDouble(text));
      case "double":
        return doubleLiteral(parseDouble(text));
      case "varbinary":
        return sketchLiteral(text);
      default:
        return "CAST(DECIMAL '" + text + "' AS " + type + ")";
    }
  }

  // ------------------------------------------------------------------ scalar functions

  private void runScalar(String id, Map<String, Object> c, Map<?, ?> expect) {
    String function = (String) c.get("function");
    List<?> args = (List<?>) c.get("args");
    String kind = function.substring("euler_sketch_".length());

    String[] signature = signature(kind);
    assertEquals(signature.length - 1, args.size(), id);
    String resultKind = signature[signature.length - 1];
    List<String> typed = new ArrayList<>();
    List<String> bare = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (int i = 0; i < args.size(); i++) {
      Object a = args.get(i);
      String type;
      String sql;
      switch (signature[i]) {
        case "text":
          type = "varchar";
          sql = a == null ? null : "'" + ((String) a).replace("'", "''") + "'";
          break;
        case "double":
          type = "double";
          sql = a == null ? null : doubleLiteral(parseDouble((String) a));
          break;
        case "doubles":
          type = "array(double)";
          sql = a == null ? null : arrayLiteral(a);
          break;
        default:
          type = "varbinary";
          sql = a == null ? null : sketchLiteral((String) a);
      }
      typed.add(sql == null ? "CAST(NULL AS " + type + ")" : sql);
      bare.add(sql == null ? "NULL" : sql);
      names.add("a" + i);
    }

    // 1. Arguments as literals; a NULL is an untyped NULL.
    check(id + " [literals]", expect,
        "SELECT " + function + "(" + String.join(", ", bare) + ")", resultKind, 1);
    // 2. Arguments as the columns of a row.
    String columns = String.join(", ", names);
    check(id + " [columns]", expect,
        "SELECT " + function + "(" + columns + ") FROM (VALUES (" + String.join(", ", typed)
            + ")) AS t(" + columns + ")",
        resultKind, 1);
  }

  // ------------------------------------------------------------------ comparing

  private static void check(String what, Map<?, ?> expect, String sql, String kind, int wantRows) {
    // A ROW is read field by field, by the spec's names, after a first column that says whether
    // the row itself is NULL.
    String[] fields = kind.contains(":") ? kind.substring(kind.indexOf(':') + 1).split(",") : null;
    if (fields != null) {
      sql = "SELECT r IS NULL, r." + String.join(", r.", fields) + " FROM (" + sql + ") AS x(r)";
    }
    List<List<Object>> rows;
    try {
      rows = TrinoTestCluster.rows(sql);
    } catch (RuntimeException e) {
      if (!expect.containsKey("error")) {
        throw new AssertionError(what + ": expected " + expect + " but the query failed: " + sql, e);
      }
      assertEquals(expect.get("error"), TrinoTestCluster.errorCode(e), what + ": " + e);
      return;
    }
    if (expect.containsKey("error")) {
      fail(what + ": expected error " + expect.get("error") + " but got " + rows + " from " + sql);
    }
    assertEquals(wantRows, rows.size(), what);
    Object want = expect.get("result");
    for (List<Object> row : rows) {
      Object got = row.get(0);
      if (fields != null) {
        if (want == null) {
          assertEquals(Boolean.TRUE, got, what + ": expected a NULL row, got " + row);
          continue;
        }
        assertEquals(Boolean.FALSE, got, what + ": got a NULL row, expected " + want);
        Map<String, Object> shown = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i++) {
          Object field = row.get(i + 1);
          shown.put(fields[i], field == null ? null
              : kind.startsWith("bigints") ? Long.toString((Long) field) : Double.toHexString((Double) field));
        }
        assertEquals(want, shown, what);
        continue;
      }
      if (want == null) {
        assertTrue(got == null, what + ": expected NULL, got " + show(got));
        continue;
      }
      assertTrue(got != null, what + ": got NULL, expected " + want);
      switch (kind) {
        case "sketch":
          assertEquals(want, formatBytes((byte[]) got), what);
          break;
        case "double":
          assertEquals(want, Double.toHexString((Double) got), what);
          break;
        case "doubles": {
          List<Object> hex = new ArrayList<>();
          for (Object v : (List<?>) got) {
            hex.add(v == null ? null : Double.toHexString((Double) v));
          }
          assertEquals(want, hex, what);
          break;
        }
        case "bigint":
          assertEquals(want, Long.toString((Long) got), what);
          break;
        case "integer":
          assertEquals(want, Integer.toString((Integer) got), what);
          break;
        default:
          assertEquals(want, got, what);
      }
    }
  }

  private static String show(Object got) {
    return got instanceof byte[] ? formatBytes((byte[]) got) : String.valueOf(got);
  }

  // ------------------------------------------------------------------ value encodings

  static double parseDouble(String text) {
    switch (text) {
      case "NaN": return Double.NaN;
      case "Infinity": return Double.POSITIVE_INFINITY;
      case "-Infinity": return Double.NEGATIVE_INFINITY;
      default: return Double.parseDouble(text);
    }
  }

  /** A double by its 64 bits, so no decimal text is parsed on the way in. */
  static String doubleLiteral(double value) {
    return "from_ieee754_64(from_hex('" + String.format("%016x", Double.doubleToRawLongBits(value)) + "'))";
  }

  static String realLiteral(float value) {
    return "from_ieee754_32(from_hex('" + String.format("%08x", Float.floatToRawIntBits(value)) + "'))";
  }

  /** Sketch bytes written as spaced hex pairs, as the suite spells them. */
  static String sketchLiteral(String spacedHex) {
    return "from_hex('" + spacedHex.replace(" ", "") + "')";
  }

  static String formatBytes(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte b : bytes) {
      if (out.length() > 0) {
        out.append(' ');
      }
      out.append(String.format("%02x", b & 0xFF));
    }
    return out.toString();
  }
}
