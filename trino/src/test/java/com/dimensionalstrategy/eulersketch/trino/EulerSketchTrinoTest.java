package com.dimensionalstrategy.eulersketch.trino;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import io.trino.spi.Plugin;
import io.trino.spi.TrinoException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The plugin's own tests, beyond the shared engine suite: how Trino finds it, what Trino's
 * analyzer accepts and rejects, and aggregation over tables read on every node of the cluster,
 * compared byte for byte with the Java library.
 */
class EulerSketchTrinoTest {
  private static final String WORKED_EXAMPLE = "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00";

  private static List<List<Object>> rows(String sql) {
    return TrinoTestCluster.rows(sql);
  }

  private static Object one(String sql) {
    List<List<Object>> rows = rows(sql);
    assertEquals(1, rows.size(), sql);
    return rows.get(0).get(0);
  }

  private static String hex(Object bytes) {
    return EngineConformanceTest.formatBytes((byte[]) bytes);
  }

  /** A value's type, without the quotes that newer versions put around a row's field names. */
  private static String typeOf(String expression) {
    return ((String) one("SELECT typeof(" + expression + ")")).replace("\"", "");
  }

  /** The failure's message, and a check that the query did fail. */
  private static String failure(String sql) {
    RuntimeException e = assertThrows(RuntimeException.class, () -> rows(sql), sql);
    return String.valueOf(e.getMessage());
  }

  // ------------------------------------------------------------------ registration

  @Test
  void trinoFindsThePluginThroughItsServiceFile() {
    List<String> found = new ArrayList<>();
    for (Plugin plugin : ServiceLoader.load(Plugin.class)) {
      found.add(plugin.getClass().getName());
    }
    assertTrue(found.contains(EulerSketchPlugin.class.getName()), found.toString());
  }

  @Test
  void thePluginAddsEveryFunction() {
    TreeSet<String> names = new TreeSet<>();
    for (List<Object> row : rows("SHOW FUNCTIONS LIKE 'euler_%'")) {
      names.add((String) row.get(0));
    }
    assertEquals(
        new TreeSet<>(Arrays.asList(
            "euler_sketch_agg", "euler_sketch_merge_agg", "euler_sketch_merge",
            "euler_sketch_quantile", "euler_sketch_quantiles", "euler_sketch_count",
            "euler_sketch_accuracy", "euler_sketch_accuracy_level", "euler_sketch_to_text",
            "euler_sketch_from_text", "euler_approx_percentile", "euler_approx_percentiles",
            "euler_sketch_rank_bounds", "euler_sketch_count_between_bounds",
            "euler_sketch_quantile_with_bounds", "euler_sketch_sum", "euler_sketch_mean",
            "euler_sketch_sum_with_bounds", "euler_sketch_mean_with_bounds", "euler_sketch_subtract",
            "euler_sketch_ab_mann_whitney", "euler_sketch_ab_threshold_test")),
        names);
  }

  @Test
  void showFunctionsSaysTheLevelIsNotAScalingFactor() {
    boolean said = false;
    for (List<Object> row : rows("SHOW FUNCTIONS LIKE 'euler_sketch_agg'")) {
      said |= row.toString().contains("not the scaling factor");
    }
    assertTrue(said);
  }

  // ------------------------------------------------------------------ plain SQL

  @Test
  void theWorkedExampleInPlainSql() {
    // Unlike the suite's bit-exact literals, these are ordinary SQL: decimals such as 1.01.
    String values = "(VALUES 1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0, -1.5) AS t(x)";
    assertEquals(WORKED_EXAMPLE, hex(one("SELECT euler_sketch_agg(x) FROM " + values)));
    assertEquals("ASoQAQQABQB8AgcBKAA=",
        one("SELECT euler_sketch_to_text(euler_sketch_agg(x)) FROM " + values));
    assertEquals(10L, one("SELECT euler_sketch_count(euler_sketch_agg(x)) FROM " + values));
    assertEquals(5, one("SELECT euler_sketch_accuracy_level(euler_sketch_agg(x)) FROM " + values));
    assertEquals(WORKED_EXAMPLE,
        hex(one("SELECT euler_sketch_from_text('ASoQAQQABQB8AgcBKAA=')")));
  }

  @Test
  void quantilesTakeOrdinaryNumberLiterals() {
    String sketch = EngineConformanceTest.sketchLiteral(WORKED_EXAMPLE);
    EulerSketch reference = EulerSketch.decode(parse(WORKED_EXAMPLE));
    // 0.5 is a decimal literal in Trino and 0 and 1 are integers; all three become doubles.
    assertEquals(reference.quantile(0.5).getAsDouble(),
        one("SELECT euler_sketch_quantile(" + sketch + ", 0.5)"));
    assertEquals(reference.quantile(0.0).getAsDouble(),
        one("SELECT euler_sketch_quantile(" + sketch + ", 0)"));
    assertEquals(reference.quantile(1.0).getAsDouble(),
        one("SELECT euler_sketch_quantile(" + sketch + ", 1)"));
    assertEquals(
        Arrays.asList(reference.quantile(0.5).getAsDouble(), reference.quantile(0.99).getAsDouble()),
        one("SELECT euler_sketch_quantiles(" + sketch + ", ARRAY[0.5, 0.99])"));
    assertEquals(reference.relativeAccuracy(), one("SELECT euler_sketch_accuracy(" + sketch + ")"));
  }

  @Test
  void resultTypesAreTheSpecs() {
    String sketch = EngineConformanceTest.sketchLiteral(WORKED_EXAMPLE);
    assertEquals("varbinary", one("SELECT typeof(euler_sketch_agg(x)) FROM (VALUES 1) AS t(x)"));
    assertEquals("varbinary", one("SELECT typeof(euler_sketch_merge_agg(" + sketch + "))"));
    assertEquals("varbinary", one("SELECT typeof(euler_sketch_merge(" + sketch + ", " + sketch + "))"));
    assertEquals("double", one("SELECT typeof(euler_sketch_quantile(" + sketch + ", 0.5))"));
    assertEquals("array(double)", one("SELECT typeof(euler_sketch_quantiles(" + sketch + ", ARRAY[0.5]))"));
    assertEquals("bigint", one("SELECT typeof(euler_sketch_count(" + sketch + "))"));
    assertEquals("double", one("SELECT typeof(euler_sketch_accuracy(" + sketch + "))"));
    assertEquals("integer", one("SELECT typeof(euler_sketch_accuracy_level(" + sketch + "))"));
    assertEquals("varchar", one("SELECT typeof(euler_sketch_to_text(" + sketch + "))"));
    assertEquals("varbinary", one("SELECT typeof(euler_sketch_from_text('AQAQ'))"));
  }

  // ------------------------------------------------------------------ what the analyzer rejects

  @Test
  void valuesMustBeNumbersAndAreNeverCast() {
    assertTrue(failure("SELECT euler_sketch_agg(x) FROM (VALUES 'a') AS t(x)")
        .contains("Unexpected parameters"));
    assertTrue(failure("SELECT euler_sketch_agg(x) FROM (VALUES true) AS t(x)")
        .contains("Unexpected parameters"));
    assertTrue(failure("SELECT euler_sketch_agg(x) FROM (VALUES DATE '2026-01-01') AS t(x)")
        .contains("Unexpected parameters"));
    assertTrue(failure("SELECT euler_sketch_quantile('AQAQ', 0.5)").contains("Unexpected parameters"));
  }

  @Test
  void theLevelIsAWholeNumber() {
    String values = " FROM (VALUES 1e0, 2e0) AS t(x)";
    Object level7 = one("SELECT euler_sketch_agg(x, 7)" + values);
    assertEquals(hex(level7), hex(one("SELECT euler_sketch_agg(x, TINYINT '7')" + values)));
    assertEquals(hex(level7), hex(one("SELECT euler_sketch_agg(x, SMALLINT '7')" + values)));
    assertEquals(7, one("SELECT euler_sketch_accuracy_level(euler_sketch_agg(x, 7))" + values));
    // A decimal, a double, a BIGINT or text is not a level, and Trino says so before running.
    for (String bad : new String[] {"7.0", "7e0", "BIGINT '7'", "'7'"}) {
      assertTrue(failure("SELECT euler_sketch_agg(x, " + bad + ")" + values)
          .contains("Unexpected parameters"), bad);
    }
  }

  // ------------------------------------------------------------------ a level from a column

  @Test
  void aLevelColumnWhoseRowsAgreeIsAccepted() {
    // The allowance docs/SPEC.md makes for Trino, which cannot tell a constant from a column.
    // It is the suite's agg-error-level-column case, which Spark rejects.
    String table = " FROM (VALUES (1e0, 5), (2e0, 5)) AS t(x, lvl)";
    assertEquals(
        hex(one("SELECT euler_sketch_agg(x, 5)" + table)),
        hex(one("SELECT euler_sketch_agg(x, lvl)" + table)));
    // Each group has its own sketch, so groups may differ.
    List<List<Object>> groups = rows(
        "SELECT lvl, euler_sketch_accuracy_level(euler_sketch_agg(x, lvl))"
            + " FROM (VALUES (1e0, 3), (2e0, 3), (3e0, 9)) AS t(x, lvl) GROUP BY lvl");
    assertEquals(2, groups.size());
    for (List<Object> group : groups) {
      assertEquals(group.get(0), group.get(1));
    }
  }

  @Test
  void aLevelThatChangesWithinAGroupFailsOnOneWorkerOrAcrossWorkers() {
    assertTrue(failure("SELECT euler_sketch_agg(x, lvl) FROM (VALUES (1e0, 5), (2e0, 6)) AS t(x, lvl)")
        .contains("(invalid_accuracy_level)"));
    // Rows of both levels are read on every node, so the disagreement may only show when the
    // workers' partial sketches meet.
    assertTrue(failure("SELECT euler_sketch_agg(totalprice, IF(orderkey % 2 = 0, 5, 6)) FROM tpch.tiny.orders")
        .contains("(invalid_accuracy_level)"));
    assertTrue(failure("SELECT euler_sketch_agg(totalprice, IF(orderkey < 30000, 5, 6)) FROM tpch.tiny.orders")
        .contains("(invalid_accuracy_level)"));
    assertTrue(failure("SELECT euler_sketch_agg(x, lvl) FROM (VALUES (1e0, 5), (2e0, NULL)) AS t(x, lvl)")
        .contains("(invalid_accuracy_level)"));
    // A NULL value is skipped before its level is looked at, as in every engine.
    assertNull(one("SELECT euler_sketch_agg(x, 99) FROM (VALUES CAST(NULL AS double)) AS t(x)"));
  }

  // ------------------------------------------------------------------ errors

  @Test
  void runtimeErrorsNameTheFunctionAndTheReason() {
    String message = failure("SELECT euler_sketch_count(x'00')");
    assertTrue(message.startsWith("euler_sketch_count: "), message);
    assertTrue(message.endsWith("(malformed_sketch)"), message);
    message = failure("SELECT euler_sketch_quantile(from_hex('010010'), 1.5)");
    assertTrue(message.startsWith("euler_sketch_quantile: "), message);
    assertTrue(message.endsWith("(invalid_quantile)"), message);
    message = failure("SELECT euler_sketch_merge(from_hex('010004'), from_hex('010006'))");
    assertTrue(message.endsWith("(incompatible_factors)"), message);
  }

  @Test
  void errorsAreUserErrorsToTrino() {
    TrinoException e = assertThrows(TrinoException.class,
        () -> SketchOps.checkQuantile("euler_sketch_quantile", Double.NaN));
    assertEquals("INVALID_FUNCTION_ARGUMENT", e.getErrorCode().getName());
    assertEquals("USER_ERROR", e.getErrorCode().getType().name());
  }

  // ------------------------------------------------------------------ tables on every node

  @Test
  void groupedAggregationOverATableMatchesTheLibrary() {
    // 15,000 orders, read in splits on every node and grouped three ways.
    Map<String, LadderEulerSketch> reference = new HashMap<>();
    LadderEulerSketch all = LadderEulerSketch.ofAccuracyLevel(8);
    for (List<Object> row : rows("SELECT orderstatus, totalprice FROM tpch.tiny.orders")) {
      reference.computeIfAbsent((String) row.get(0), k -> LadderEulerSketch.ofAccuracyLevel(8))
          .add((Double) row.get(1));
      all.add((Double) row.get(1));
    }
    List<List<Object>> groups = rows(
        "SELECT orderstatus, euler_sketch_agg(totalprice, 8) FROM tpch.tiny.orders GROUP BY orderstatus");
    assertEquals(reference.size(), groups.size());
    for (List<Object> group : groups) {
      assertArrayEquals(reference.get(group.get(0)).encode(), (byte[]) group.get(1), group.get(0).toString());
    }
    assertArrayEquals(all.encode(),
        (byte[]) one("SELECT euler_sketch_agg(totalprice, 8) FROM tpch.tiny.orders"));
    // Sketches per customer, about 1,000 groups, merged back into one: the same bytes again.
    assertArrayEquals(all.encode(), (byte[]) one(
        "SELECT euler_sketch_merge_agg(s) FROM (SELECT euler_sketch_agg(totalprice, 8) AS s"
            + " FROM tpch.tiny.orders GROUP BY custkey)"));
    assertEquals(15000L, one(
        "SELECT euler_sketch_count(euler_sketch_merge_agg(s)) FROM (SELECT euler_sketch_agg(totalprice) AS s"
            + " FROM tpch.tiny.orders GROUP BY orderdate)"));
  }

  @Test
  void integerAndDecimalColumnsUseTheLibraryConversion() {
    LadderEulerSketch keys = new LadderEulerSketch();
    LadderEulerSketch prices = LadderEulerSketch.ofAccuracyLevel(12);
    LadderEulerSketch wide = LadderEulerSketch.ofAccuracyLevel(12);
    for (List<Object> row : rows(
        "SELECT orderkey, CAST(totalprice AS decimal(12,2)),"
            + " CAST(totalprice AS decimal(38,20)) * 1000000000 FROM tpch.tiny.orders")) {
      keys.addLong((Long) row.get(0));
      prices.addDecimal((BigDecimal) row.get(1));
      wide.addDecimal((BigDecimal) row.get(2));
    }
    assertArrayEquals(keys.encode(), (byte[]) one("SELECT euler_sketch_agg(orderkey) FROM tpch.tiny.orders"));
    assertArrayEquals(prices.encode(), (byte[]) one(
        "SELECT euler_sketch_agg(CAST(totalprice AS decimal(12,2)), 12) FROM tpch.tiny.orders"));
    assertArrayEquals(wide.encode(), (byte[]) one(
        "SELECT euler_sketch_agg(CAST(totalprice AS decimal(38,20)) * 1000000000, 12) FROM tpch.tiny.orders"));
  }

  @Test
  void levelsMergeAtTheCoarserOne() {
    assertEquals(5, one(
        "SELECT euler_sketch_accuracy_level(euler_sketch_merge_agg(s)) FROM ("
            + "SELECT euler_sketch_agg(totalprice, 8) AS s FROM tpch.tiny.orders"
            + " UNION ALL SELECT euler_sketch_agg(totalprice, 5) FROM tpch.tiny.orders)"));
    assertEquals(3, one(
        "SELECT euler_sketch_accuracy_level(euler_sketch_merge("
            + "(SELECT euler_sketch_agg(totalprice, 3) FROM tpch.tiny.orders),"
            + "(SELECT euler_sketch_agg(totalprice, 11) FROM tpch.tiny.orders)))"));
  }

  @Test
  void windowsFiltersAndDistinctWork() {
    String table = " FROM (VALUES (1, 1e0), (1, 2e0), (2, 2e0), (2, 2e0)) AS t(k, x)";
    List<List<Object>> rows = rows(
        "SELECT k, euler_sketch_count(euler_sketch_agg(x) OVER (PARTITION BY k))" + table);
    assertEquals(4, rows.size());
    for (List<Object> row : rows) {
      assertEquals(2L, row.get(1));
    }
    assertEquals(2L, one("SELECT euler_sketch_count(euler_sketch_agg(DISTINCT x))" + table));
    assertEquals(3L, one("SELECT euler_sketch_count(euler_sketch_agg(x) FILTER (WHERE x > 1))" + table));
    assertNull(one("SELECT euler_sketch_agg(x) FILTER (WHERE x > 5)" + table));
  }

  // ------------------------------------------------------------------ the state between stages

  @Test
  void theMergeStateRemembersEveryFactorBetweenStages() {
    // Factors 4 and 2 on one worker, 6 on another: 2 divides both, but 4 and 6 still conflict.
    Merged first = new Merged();
    first.add(new EulerSketch(4));
    first.add(new EulerSketch(2));
    Merged second = new Merged();
    second.add(new EulerSketch(6));
    Merged arrived = Merged.fromBytes(first.toBytes());
    assertEquals(2, arrived.sketch().scalingFactor());
    TrinoException e =
        assertThrows(TrinoException.class, () -> arrived.addAll(Merged.fromBytes(second.toBytes())));
    assertTrue(e.getMessage().endsWith("(incompatible_factors)"), e.getMessage());
  }

// ------------------------------------------------------------------ the functions added for 0.1.0

  @Test
  void percentilesInOneCallMatchTheSketchFunctions() {
    // Several groups over the cluster's workers, an integer column, a decimal q and a level.
    List<List<Object>> groups = rows(
        "SELECT regionkey, euler_approx_percentile(nationkey, 0.5),"
            + " euler_sketch_quantile(euler_sketch_agg(nationkey), 0.5),"
            + " euler_approx_percentiles(nationkey, ARRAY[0.1, 0.5, 0.99], 9),"
            + " euler_sketch_quantiles(euler_sketch_agg(nationkey, 9), ARRAY[0.1, 0.5, 0.99]),"
            + " euler_approx_percentile(nationkey, 1), typeof(euler_approx_percentile(nationkey, 0.5)),"
            + " typeof(euler_approx_percentiles(nationkey, ARRAY[0.5]))"
            + " FROM tpch.tiny.nation GROUP BY regionkey");
    assertEquals(5, groups.size());
    for (List<Object> group : groups) {
      assertEquals(group.get(2), group.get(1), group.toString());
      assertEquals(group.get(4), group.get(3), group.toString());
      assertTrue((Double) group.get(5) >= (Double) group.get(1), group.toString());
      assertEquals("double", group.get(6));
      assertEquals("array(double)", group.get(7));
    }
    // As a window function, under a filter, and with nothing to count.
    assertTrue(one("SELECT euler_approx_percentile(nationkey, 0.5) OVER () FROM tpch.tiny.nation LIMIT 1") != null);
    assertEquals(
        one("SELECT euler_sketch_quantile(euler_sketch_agg(nationkey), 0.5) FROM tpch.tiny.nation WHERE regionkey = 1"),
        one("SELECT euler_approx_percentile(nationkey, 0.5) FILTER (WHERE regionkey = 1) FROM tpch.tiny.nation"));
    assertTrue(one("SELECT euler_approx_percentiles(nationkey, ARRAY[0.5]) FROM tpch.tiny.nation WHERE regionkey > 99") == null);
  }

  @Test
  void aQuantileColumnWhoseRowsAgreeIsAccepted() {
    // The same allowance as for the level: the suite's percentile-error-q-column and
    // percentiles-error-array-column cases, which Spark rejects.
    String table = " FROM (VALUES (1e0, 5e-1, ARRAY[5e-1, 9e-1]), (2e0, 5e-1, ARRAY[5e-1, 9e-1])) AS t(x, q, qs)";
    assertEquals(
        one("SELECT euler_approx_percentile(x, 5e-1)" + table),
        one("SELECT euler_approx_percentile(x, q)" + table));
    assertEquals(
        one("SELECT euler_approx_percentiles(x, ARRAY[5e-1, 9e-1])" + table),
        one("SELECT euler_approx_percentiles(x, qs)" + table));
    // Each group has its own q.
    List<List<Object>> groups = rows(
        "SELECT q, euler_approx_percentile(x, q) FROM (VALUES (1e0, 0e0), (2e0, 0e0), (3e0, 1e0), (4e0, 1e0))"
            + " AS t(x, q) GROUP BY q");
    assertEquals(2, groups.size());
  }

  @Test
  void aQuantileThatChangesWithinAGroupFailsOnOneWorkerOrAcrossWorkers() {
    assertTrue(failure("SELECT euler_approx_percentile(x, q) FROM (VALUES (1e0, 5e-1), (2e0, 9e-1)) AS t(x, q)")
        .contains("(invalid_quantile)"));
    assertTrue(failure("SELECT euler_approx_percentile(x, q) FROM (VALUES (1e0, 5e-1), (2e0, NULL)) AS t(x, q)")
        .contains("(invalid_quantile)"));
    assertTrue(failure(
        "SELECT euler_approx_percentiles(x, q) FROM (VALUES (1e0, ARRAY[5e-1]), (2e0, ARRAY[5e-1, 5e-1])) AS t(x, q)")
        .contains("(invalid_quantile)"));
    // Rows that reach different workers disagree only when their partial states meet.
    assertTrue(failure(
        "SELECT euler_approx_percentile(nationkey, CAST(nationkey % 2 AS double)) FROM tpch.tiny.nation")
        .contains("(invalid_quantile)"));
    assertTrue(failure("SELECT euler_approx_percentile(x, 50) FROM (VALUES 1e0) AS t(x)")
        .contains("(invalid_quantile)"));
    assertTrue(failure("SELECT euler_approx_percentile(x, 0.5, 17) FROM (VALUES 1e0) AS t(x)")
        .contains("euler_approx_percentile:"));
  }

  @Test
  void resultsWithSeveralFieldsAreRowsWithTheSpecsNames() {
    String sketch = EngineConformanceTest.sketchLiteral(WORKED_EXAMPLE);
    assertEquals("row(lower double, upper double)",
        typeOf("euler_sketch_rank_bounds(" + sketch + ", 1)"));
    assertEquals("row(lower bigint, upper bigint)",
        typeOf("euler_sketch_count_between_bounds(" + sketch + ", 1, 2)"));
    assertEquals(
        "row(value double, value_lower double, value_upper double, rank_lower double, rank_upper double)",
        typeOf("euler_sketch_quantile_with_bounds(" + sketch + ", 0.5)"));
    assertEquals("row(value double, lower double, upper double)",
        typeOf("euler_sketch_sum_with_bounds(" + sketch + ")"));
    assertEquals("row(value double, lower double, upper double)",
        typeOf("euler_sketch_mean_with_bounds(" + sketch + ")"));
    assertEquals(
        "row(probability double, probability_lower double, probability_upper double, p_value double)",
        typeOf("euler_sketch_ab_mann_whitney(" + sketch + ", " + sketch + ")"));
    assertEquals("row(share_a double, share_b double, p_value double)",
        typeOf("euler_sketch_ab_threshold_test(" + sketch + ", " + sketch + ", 1)"));
    assertEquals("double", typeOf("euler_sketch_sum(" + sketch + ")"));
    assertEquals("double", typeOf("euler_sketch_mean(" + sketch + ")"));
    assertEquals("varbinary", typeOf("euler_sketch_subtract(" + sketch + ", " + sketch + ")"));

    // Ordinary number literals, and fields read by name.
    assertEquals(6L, one("SELECT euler_sketch_count_between_bounds(" + sketch + ", NULL, 1.02).upper"));
    assertEquals(
        one("SELECT euler_sketch_quantile(" + sketch + ", 0.5)"),
        one("SELECT euler_sketch_quantile_with_bounds(" + sketch + ", 0.5).value"));
    assertEquals(1.0, one("SELECT euler_sketch_ab_mann_whitney(" + sketch + ", " + sketch + ").p_value"));
    assertEquals(0L, one("SELECT euler_sketch_count(euler_sketch_subtract(" + sketch + ", " + sketch + "))"));
    assertTrue(failure("SELECT euler_sketch_count_between_bounds(" + sketch + ", 2, 1)").contains("(invalid_range)"));
    assertTrue(failure("SELECT euler_sketch_rank_bounds(" + sketch + ", nan())").contains("(invalid_value)"));
    assertTrue(failure("SELECT euler_sketch_subtract(from_hex('010010'), " + sketch + ")")
        .contains("(negative_count)"));
  }

    private static byte[] parse(String spacedHex) {
    String[] parts = spacedHex.split(" ");
    byte[] out = new byte[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = (byte) Integer.parseInt(parts[i], 16);
    }
    return out;
  }
}
