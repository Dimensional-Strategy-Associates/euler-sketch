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
      assertEquals(1, envelope.get("format"));
      assertEquals(1, envelope.get("sketch_version"));
      for (Object o : (List<?>) envelope.get("cases")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) o;
        String id = (String) c.get("id");
        assertTrue(ids.add(id), "duplicate case id " + id);
        Map<?, ?> expect = (Map<?, ?>) c.get("expect");
        assertEquals(1, expect.size(), id);
        if ("aggregate".equals(c.get("op"))) {
          assertEquals(keys(c, "type", "values", "accuracy_level"), c.keySet(), id);
          if (isAgreeingLevelColumn(c)) {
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
    assertTrue(leftOut.size() <= 1, "more cases left out than the contract allows: " + leftOut);
  }

  /**
   * The contract's allowance for an engine that cannot tell a constant from a column: a level
   * read from a column whose rows all agree. Trino accepts it, and EulerSketchTrinoTest pins
   * what it returns.
   */
  private static boolean isAgreeingLevelColumn(Map<String, Object> c) {
    Object level = c.get("accuracy_level");
    return level instanceof List && new HashSet<Object>((List<?>) level).size() == 1;
  }

  /** The keys a case may have: the common ones, and those listed that it does have. */
  private static Set<String> keys(Map<String, Object> c, String... own) {
    Set<String> out = new HashSet<>(Arrays.asList("id", "op", "note", "function", "expect"));
    for (String k : own) {
      if (c.containsKey(k) || !k.equals("accuracy_level")) {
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

    List<String> rows = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      String rowLevel = level instanceof List ? (String) ((List<?>) level).get(i) : "NULL";
      rows.add("(" + i + ", " + literal(type, values.get(i)) + ", CAST(" + rowLevel + " AS integer))");
    }
    List<String> reversed = new ArrayList<>(rows);
    Collections.reverse(reversed);

    List<String> calls = new ArrayList<>();
    if (!hasLevel) {
      calls.add(function + "(v)");
    } else if (level == null) {
      calls.add(function + "(v, NULL)");
      calls.add(function + "(v, CAST(NULL AS integer))");
    } else if (level instanceof List) {
      calls.add(function + "(v, lvl)");
    } else {
      calls.add(function + "(v, " + level + ")");
    }

    String table = table(type, rows);
    for (String call : calls) {
      List<String> layouts = Arrays.asList(
          "SELECT " + call + " FROM " + table,
          "SELECT " + call + " FROM " + table(type, reversed),
          // Each row joins exactly one of the 25 nations, and the join runs on every worker.
          "SELECT " + call + " FROM " + table + " JOIN tpch.tiny.nation n ON n.nationkey = t.i % 25",
          "SELECT " + call + " FROM " + table + " CROSS JOIN (VALUES 1, 2, 3) g(g) GROUP BY g");
      for (int layout = 0; layout < layouts.size(); layout++) {
        check(id + " [" + call + ", layout " + layout + "]", expect, layouts.get(layout), "sketch",
            // A GROUP BY over no rows has no groups, so that layout returns nothing to compare.
            layout == 3 ? (rows.isEmpty() ? 0 : 3) : 1);
      }
    }
  }

  /** The case's rows as a table t(i, v, lvl); one that keeps its column types when empty. */
  private static String table(String type, List<String> rows) {
    if (rows.isEmpty()) {
      return "(SELECT * FROM (VALUES (0, CAST(NULL AS " + type + "), CAST(NULL AS integer)))"
          + " AS e(i, v, lvl) WHERE i < 0) AS t";
    }
    return "(VALUES " + String.join(", ", rows) + ") AS t(i, v, lvl)";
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

    List<String> typed = new ArrayList<>();
    List<String> bare = new ArrayList<>();
    for (int i = 0; i < args.size(); i++) {
      Object a = args.get(i);
      String type;
      String sql;
      if (i == 0 && kind.equals("from_text")) {
        type = "varchar";
        sql = a == null ? null : "'" + ((String) a).replace("'", "''") + "'";
      } else if (i == 1 && kind.equals("quantile")) {
        type = "double";
        sql = a == null ? null : doubleLiteral(parseDouble((String) a));
      } else if (i == 1 && kind.equals("quantiles")) {
        type = "array(double)";
        if (a == null) {
          sql = null;
        } else {
          List<String> qs = new ArrayList<>();
          for (Object q : (List<?>) a) {
            qs.add(q == null ? "CAST(NULL AS double)" : doubleLiteral(parseDouble((String) q)));
          }
          sql = qs.isEmpty() ? "CAST(ARRAY[] AS array(double))" : "ARRAY[" + String.join(", ", qs) + "]";
        }
      } else {
        type = "varbinary";
        sql = a == null ? null : sketchLiteral((String) a);
      }
      typed.add(sql == null ? "CAST(NULL AS " + type + ")" : sql);
      bare.add(sql == null ? "NULL" : sql);
    }
    String resultKind = kind.equals("merge") || kind.equals("from_text") ? "sketch"
        : kind.equals("quantile") || kind.equals("accuracy") ? "double"
        : kind.equals("quantiles") ? "doubles"
        : kind.equals("count") ? "bigint"
        : kind.equals("accuracy_level") ? "integer" : "text";

    // 1. Arguments as literals; a NULL is an untyped NULL.
    check(id + " [literals]", expect,
        "SELECT " + function + "(" + String.join(", ", bare) + ")", resultKind, 1);
    // 2. Arguments as the columns of a row.
    String columns = args.size() == 1 ? "a0" : "a0, a1";
    check(id + " [columns]", expect,
        "SELECT " + function + "(" + columns + ") FROM (VALUES (" + String.join(", ", typed)
            + ")) AS t(" + columns + ")",
        resultKind, 1);
  }

  // ------------------------------------------------------------------ comparing

  private static void check(String what, Map<?, ?> expect, String sql, String kind, int wantRows) {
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
