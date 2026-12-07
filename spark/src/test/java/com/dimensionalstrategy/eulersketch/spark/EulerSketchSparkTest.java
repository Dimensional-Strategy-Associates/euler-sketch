package com.dimensionalstrategy.eulersketch.spark;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.analysis.FunctionRegistry;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the shared engine suite cannot say because it is about Spark itself: how the functions
 * are registered, grouping and shuffles on real data, Parquet, the DataFrame API, SQL literals
 * and the errors Spark reports before a query runs.
 */
class EulerSketchSparkTest {
  private static final String WORKED_TEXT = "ASoQAQQABQB8AgcBKAA=";
  private static final String WORKED_VALUES =
      "VALUES (1.0D), (1.0D), (1.0D), (1.01D), (1.03D), (1.03D), (1.05D), (2.0D), (0.0D), (-1.5D)";

  private final SparkSession spark = SparkTestSession.get();

  private Row one(String sql) {
    List<Row> rows = spark.sql(sql).collectAsList();
    assertEquals(1, rows.size(), sql);
    return rows.get(0);
  }

  private String failureCode(String sql) {
    Exception e = assertThrows(Exception.class, () -> spark.sql(sql).collectAsList(), sql);
    String code = SparkTestSession.errorCode(e);
    assertNotNull(code, sql + " failed without a code: " + e);
    return code;
  }

  // ------------------------------------------------------------------ registration

  @Test
  void theExtensionAddsAllTenFunctions() {
    List<String> expected = Arrays.asList(
        "euler_sketch_agg", "euler_sketch_merge_agg", "euler_sketch_merge", "euler_sketch_quantile",
        "euler_sketch_quantiles", "euler_sketch_count", "euler_sketch_accuracy",
        "euler_sketch_accuracy_level", "euler_sketch_to_text", "euler_sketch_from_text");
    assertEquals(expected, scala.collection.JavaConverters.seqAsJavaList(EulerSketchFunctions.names()));
    List<String> shown = new ArrayList<>();
    for (Row r : spark.sql("SHOW FUNCTIONS LIKE 'euler_sketch_*'").collectAsList()) {
      shown.add(r.getString(0));
    }
    assertEquals(10, shown.size(), shown.toString());
    assertTrue(shown.containsAll(expected), shown.toString());
  }

  @Test
  void describeFunctionSaysTheLevelIsNotAScalingFactor() {
    StringBuilder text = new StringBuilder();
    for (Row r : spark.sql("DESCRIBE FUNCTION euler_sketch_agg").collectAsList()) {
      text.append(r.getString(0)).append('\n');
    }
    assertTrue(text.toString().contains("euler_sketch_agg(value[, accuracy_level])"), text.toString());
    assertTrue(text.toString().contains("not a scaling factor"), text.toString());
  }

  @Test
  void registerAddsTheFunctionsToARunningSession() throws Exception {
    // A second session with its function registry emptied stands in for one started without
    // the extension.
    SparkSession bare = spark.newSession();
    Object state = bare.getClass().getMethod("sessionState").invoke(bare);
    FunctionRegistry registry =
        (FunctionRegistry) state.getClass().getMethod("functionRegistry").invoke(state);
    registry.clear();
    assertThrows(Exception.class,
        () -> bare.sql("SELECT euler_sketch_count(euler_sketch_from_text('AQAQ'))").collectAsList());

    EulerSketchFunctions.register(bare);
    assertEquals(0L,
        bare.sql("SELECT euler_sketch_count(euler_sketch_from_text('AQAQ'))").collectAsList().get(0).getLong(0));
    assertEquals(WORKED_TEXT,
        bare.sql("SELECT euler_sketch_to_text(euler_sketch_agg(col1)) FROM " + WORKED_VALUES)
            .collectAsList().get(0).getString(0));
  }

  @Test
  void theExtensionClassIsLoadableByName() throws Exception {
    Object extension = Class.forName("com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions")
        .getDeclaredConstructor().newInstance();
    assertTrue(extension instanceof scala.Function1);
  }

  // ------------------------------------------------------------------ plain SQL

  @Test
  void theWorkedExampleInPlainSql() {
    Row r = one("SELECT euler_sketch_to_text(s), euler_sketch_count(s), euler_sketch_accuracy_level(s),"
        + " euler_sketch_accuracy(s), euler_sketch_quantile(s, 0.5), euler_sketch_quantiles(s, array(0, 0.25, 0.9, 1))"
        + " FROM (SELECT euler_sketch_agg(col1) AS s FROM " + WORKED_VALUES + ")");
    assertEquals(WORKED_TEXT, r.getString(0));
    assertEquals(10L, r.getLong(1));
    assertEquals(5, r.getInt(2));
    assertEquals(0x1.47ab48ae45954p-7, r.getDouble(3));
    // 0.5 and the array elements are decimal literals in Spark SQL; they reach the functions as
    // the doubles 0.5, 0.25 and 0.9.
    assertEquals(0x1.028f56915c8b3p0, r.getDouble(4));
    assertEquals(
        Arrays.asList(-0x1.81b9df7eeaed8p0, 0x1.028f56915c8b3p0, 0x1.0d1ca86cd2899p0, 0x1.fe5d9bc37e8dp0),
        r.getList(5));
  }

  @Test
  void literalsOfEveryKind() {
    assertEquals(0L, one("SELECT euler_sketch_count(X'010010')").getLong(0));
    assertTrue(one("SELECT euler_sketch_count(NULL)").isNullAt(0));
    assertTrue(one("SELECT euler_sketch_quantile(X'010010', 0.5)").isNullAt(0));
    assertEquals(0, one("SELECT euler_sketch_quantiles(X'010010', array())").getList(0).size());
    assertEquals(Arrays.asList(null, null),
        one("SELECT euler_sketch_quantiles(X'010010', array(0.5, NULL))").getList(0));
    assertArrayEquals(new byte[] {1, 0, 16}, (byte[]) one("SELECT euler_sketch_from_text('AQAQ')").get(0));
    assertArrayEquals(new byte[] {1, 0, 16},
        (byte[]) one("SELECT euler_sketch_merge(X'010010', X'010020')").get(0));
    // Whole-number and decimal literals go through the library's conversion.
    assertEquals(
        one("SELECT euler_sketch_agg(col1) FROM VALUES (1.0D), (2.0D), (3.0D)").get(0) == null ? null
            : EngineConformanceTest.formatBytes((byte[]) one("SELECT euler_sketch_agg(col1) FROM VALUES (1.0D), (2.0D), (3.0D)").get(0)),
        EngineConformanceTest.formatBytes((byte[]) one("SELECT euler_sketch_agg(col1) FROM VALUES (1), (2), (3)").get(0)));
    assertEquals(
        EngineConformanceTest.formatBytes((byte[]) one("SELECT euler_sketch_agg(col1) FROM VALUES (1.0D), (2.0D), (3.0D)").get(0)),
        EngineConformanceTest.formatBytes((byte[]) one("SELECT euler_sketch_agg(col1) FROM VALUES (1.00), (2.00), (3.00)").get(0)));
  }

  @Test
  void theLevelMayBeAnyWholeNumberConstant() {
    String base = "SELECT euler_sketch_accuracy_level(euler_sketch_agg(col1%s)) FROM VALUES (1.0D)";
    assertEquals(5, one(String.format(base, "")).getInt(0));
    assertEquals(16, one(String.format(base, ", 16")).getInt(0));
    assertEquals(7, one(String.format(base, ", 7L")).getInt(0));
    assertEquals(3, one(String.format(base, ", CAST(3 AS TINYINT)")).getInt(0));
    assertEquals(9, one(String.format(base, ", 4 + 5")).getInt(0));
    assertEquals("invalid_accuracy_level", failureCode(String.format(base, ", 5.0")));
    assertEquals("invalid_accuracy_level", failureCode(String.format(base, ", 5.0D")));
    assertEquals("invalid_accuracy_level", failureCode(String.format(base, ", '5'")));
    assertEquals("invalid_accuracy_level", failureCode(String.format(base, ", 17L")));
    assertEquals("invalid_accuracy_level", failureCode(String.format(base, ", CAST(col1 AS INT)")));
  }

  @Test
  void mistakesAreReportedBeforeTheQueryRuns() {
    assertEquals("wrong_argument_count", failureCode("SELECT euler_sketch_agg() FROM VALUES (1.0D)"));
    assertEquals("wrong_argument_count", failureCode("SELECT euler_sketch_agg(col1, 5, 6) FROM VALUES (1.0D)"));
    assertEquals("wrong_argument_count", failureCode("SELECT euler_sketch_count()"));
    assertEquals("wrong_argument_count", failureCode("SELECT euler_sketch_quantile(X'010010')"));
    assertEquals("wrong_argument_count", failureCode("SELECT euler_sketch_merge_agg(col1, col1) FROM VALUES (X'010010')"));
    // Values must be numeric: text and booleans are not cast.
    assertEquals("invalid_value_type", failureCode("SELECT euler_sketch_agg(col1) FROM VALUES ('1.5')"));
    assertEquals("invalid_value_type", failureCode("SELECT euler_sketch_agg(col1) FROM VALUES (true)"));
    assertEquals("invalid_value_type", failureCode("SELECT euler_sketch_agg(col1) FROM VALUES (DATE'2026-01-01')"));
    // A number is not a sketch.
    assertThrows(Exception.class, () -> spark.sql("SELECT euler_sketch_count(42)").collectAsList());
    assertThrows(Exception.class, () -> spark.sql("SELECT euler_sketch_quantiles(X'010010', 0.5)").collectAsList());
  }

  @Test
  void runtimeErrorsCarryThePluginException() {
    Exception e = assertThrows(Exception.class, () ->
        spark.sql("SELECT euler_sketch_count(col1) FROM VALUES (X'020010')").collectAsList());
    EulerSketchFunctionException found = null;
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof EulerSketchFunctionException) {
        found = (EulerSketchFunctionException) t;
      }
    }
    assertNotNull(found, "no EulerSketchFunctionException under " + e);
    assertEquals("euler_sketch_count", found.function());
    assertEquals("malformed_sketch", found.code());
    assertTrue(found.getMessage().startsWith("euler_sketch_count: "), found.getMessage());
  }

  // ------------------------------------------------------------------ real data

  /** 20,000 rows in 7 groups over 8 partitions, with NULLs, NaN and infinities mixed in. */
  private Dataset<Row> measurements(Map<Integer, LadderEulerSketch> expected, int level) {
    Random random = new Random(20261207L);
    List<Row> rows = new ArrayList<>();
    for (int i = 0; i < 20_000; i++) {
      int group = random.nextInt(7);
      Double value;
      int kind = random.nextInt(50);
      if (kind == 0) {
        value = null;
      } else if (kind == 1) {
        value = Double.NaN;
      } else if (kind == 2) {
        value = random.nextBoolean() ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
      } else if (kind == 3) {
        value = 0.0;
      } else {
        value = Math.exp(random.nextGaussian() * 3) * (random.nextInt(10) == 0 ? -1 : 1);
      }
      rows.add(RowFactory.create(group, i % 30, value));
      if (value != null) {
        expected.computeIfAbsent(group, g -> LadderEulerSketch.ofAccuracyLevel(level)).add(value);
      }
    }
    StructType schema = new StructType(new StructField[] {
      DataTypes.createStructField("g", DataTypes.IntegerType, false),
      DataTypes.createStructField("day", DataTypes.IntegerType, false),
      DataTypes.createStructField("v", DataTypes.DoubleType, true)
    });
    return spark.createDataFrame(rows, schema).repartition(8);
  }

  @Test
  void groupedAggregationAcrossPartitionsMatchesTheLibrary() {
    Map<Integer, LadderEulerSketch> expected = new HashMap<>();
    Dataset<Row> data = measurements(expected, 7);
    data.createOrReplaceTempView("measurements");
    List<Row> rows = spark.sql(
        "SELECT g, euler_sketch_agg(v, 7) AS s FROM measurements GROUP BY g").collectAsList();
    assertEquals(expected.size(), rows.size());
    for (Row r : rows) {
      assertArrayEquals(expected.get(r.getInt(0)).encode(), (byte[]) r.get(1), "group " + r.getInt(0));
    }

    // Daily sketches merged per group are the same bytes as one pass over the raw values, and so
    // are the quantiles read from them.
    List<Row> merged = spark.sql(
        "SELECT g, euler_sketch_merge_agg(s) AS s FROM ("
            + "SELECT g, day, euler_sketch_agg(v, 7) AS s FROM measurements GROUP BY g, day) GROUP BY g")
        .collectAsList();
    assertEquals(expected.size(), merged.size());
    for (Row r : merged) {
      assertArrayEquals(expected.get(r.getInt(0)).encode(), (byte[]) r.get(1), "group " + r.getInt(0));
    }
    for (Row r : spark.sql(
        "SELECT g, euler_sketch_quantile(euler_sketch_agg(v, 7), 0.99), euler_sketch_count(euler_sketch_agg(v, 7))"
            + " FROM measurements GROUP BY g").collectAsList()) {
      LadderEulerSketch sketch = expected.get(r.getInt(0));
      assertEquals(sketch.quantile(0.99).getAsDouble(), r.getDouble(1));
      assertEquals(sketch.count(), r.getLong(2));
    }
  }

  /**
   * Spark has three ways to run these aggregates: hash aggregation of sketch objects, the same
   * falling back to sorting once it holds too many groups, which writes every partial sketch
   * out as bytes and reads it back, and sort aggregation throughout. All must give the same bytes.
   */
  @Test
  void everyAggregationStrategyGivesTheSameBytes() {
    Map<Integer, LadderEulerSketch> expected = new HashMap<>();
    measurements(expected, 5).createOrReplaceTempView("strategies");
    String sql = "SELECT g, euler_sketch_merge_agg(s) FROM ("
        + "SELECT g, day, euler_sketch_agg(v) AS s FROM strategies GROUP BY g, day) GROUP BY g";
    String[][] settings = {
      {"spark.sql.objectHashAggregate.sortBased.fallbackThreshold", "2"},
      {"spark.sql.execution.useObjectHashAggregateExec", "false"}
    };
    for (String[] setting : settings) {
      String before = spark.conf().get(setting[0]);
      spark.conf().set(setting[0], setting[1]);
      try {
        List<Row> rows = spark.sql(sql).collectAsList();
        assertEquals(expected.size(), rows.size(), setting[0]);
        for (Row r : rows) {
          assertArrayEquals(expected.get(r.getInt(0)).encode(), (byte[]) r.get(1), setting[0]);
        }
        // No sketches at all in a group still gives NULL after a round trip through bytes.
        Row none = spark.sql("SELECT euler_sketch_merge_agg(s), euler_sketch_agg(v) FROM ("
            + "SELECT CAST(NULL AS BINARY) AS s, CAST(NULL AS DOUBLE) AS v FROM strategies) GROUP BY 1 = 1")
            .collectAsList().get(0);
        assertTrue(none.isNullAt(0) && none.isNullAt(1), setting[0]);
      } finally {
        spark.conf().set(setting[0], before);
      }
    }
  }

  @Test
  void levelsMergeAtTheCoarserOne() {
    Row r = one("SELECT euler_sketch_accuracy_level(euler_sketch_merge_agg(s)) FROM ("
        + "SELECT euler_sketch_agg(col1, 9) AS s FROM VALUES (1.0D), (2.0D) UNION ALL "
        + "SELECT euler_sketch_agg(col1, 6) AS s FROM VALUES (3.0D) UNION ALL "
        + "SELECT euler_sketch_agg(col1, 12) AS s FROM VALUES (4.0D))");
    assertEquals(6, r.getInt(0));
  }

  @Test
  void windowsAndDistinctWork() {
    Map<Integer, LadderEulerSketch> expected = new HashMap<>();
    measurements(expected, 5).createOrReplaceTempView("windowed");
    List<Row> rows = spark.sql(
        "SELECT DISTINCT g, euler_sketch_agg(v) OVER (PARTITION BY g) AS s FROM windowed").collectAsList();
    assertEquals(expected.size(), rows.size());
    for (Row r : rows) {
      assertArrayEquals(expected.get(r.getInt(0)).encode(), (byte[]) r.get(1));
    }
    assertEquals(3L, one("SELECT euler_sketch_count(euler_sketch_agg(DISTINCT col1))"
        + " FROM VALUES (1), (1), (2), (3), (3), (3)").getLong(0));
  }

  @Test
  void decimalAndIntegerColumnsUseTheLibraryConversion() {
    LadderEulerSketch expected = LadderEulerSketch.ofAccuracyLevel(16);
    List<Row> rows = new ArrayList<>();
    Random random = new Random(7L);
    for (int i = 0; i < 2_000; i++) {
      BigDecimal value = new BigDecimal(new java.math.BigInteger(120, random), 10)
          .multiply(BigDecimal.valueOf(random.nextBoolean() ? 1 : -1));
      long whole = random.nextLong();
      rows.add(RowFactory.create(value, whole));
      expected.addDecimal(value);
      expected.addLong(whole);
    }
    StructType schema = new StructType(new StructField[] {
      DataTypes.createStructField("d", DataTypes.createDecimalType(38, 10), true),
      DataTypes.createStructField("n", DataTypes.LongType, true)
    });
    spark.createDataFrame(rows, schema).repartition(5).createOrReplaceTempView("numbers");
    Row r = one("SELECT euler_sketch_merge(euler_sketch_agg(d, 16), euler_sketch_agg(n, 16)) FROM numbers");
    assertArrayEquals(expected.encode(), (byte[]) r.get(0));
  }

  @Test
  void sketchesSurviveParquet(@TempDir Path dir) throws IOException {
    Map<Integer, LadderEulerSketch> expected = new HashMap<>();
    measurements(expected, 5).createOrReplaceTempView("to_store");
    String path = dir.resolve("sketches.parquet").toString();
    spark.sql("SELECT g, day, euler_sketch_agg(v) AS sketch FROM to_store GROUP BY g, day")
        .write().option("compression", "zstd").parquet(path);
    assertTrue(Files.exists(dir.resolve("sketches.parquet")));

    Dataset<Row> stored = spark.read().parquet(path);
    assertEquals(DataTypes.BinaryType, stored.schema().apply("sketch").dataType());
    stored.createOrReplaceTempView("stored");
    List<Row> rows = spark.sql(
        "SELECT g, euler_sketch_merge_agg(sketch), euler_sketch_quantile(euler_sketch_merge_agg(sketch), 0.5)"
            + " FROM stored GROUP BY g").collectAsList();
    assertEquals(expected.size(), rows.size());
    for (Row r : rows) {
      LadderEulerSketch sketch = expected.get(r.getInt(0));
      assertArrayEquals(sketch.encode(), (byte[]) r.get(1));
      assertEquals(sketch.quantile(0.5).getAsDouble(), r.getDouble(2));
      // What Spark stored is what the library reads.
      assertEquals(sketch.count(), EulerSketch.decode((byte[]) r.get(1)).count());
    }
  }

  // ------------------------------------------------------------------ DataFrame API

  @Test
  void theDataFrameFunctionsMatchSql() {
    Dataset<Row> values = spark.sql("SELECT col1 AS v FROM " + WORKED_VALUES);
    Dataset<Row> sketches = values.agg(
        functions.euler_sketch_agg(org.apache.spark.sql.functions.col("v")).as("s"),
        functions.euler_sketch_agg(org.apache.spark.sql.functions.col("v"), 6).as("fine"));
    org.apache.spark.sql.Column s = org.apache.spark.sql.functions.col("s");
    org.apache.spark.sql.Column fine = org.apache.spark.sql.functions.col("fine");
    Row r = sketches.select(
        functions.euler_sketch_to_text(s),
        functions.euler_sketch_count(s),
        functions.euler_sketch_accuracy(s),
        functions.euler_sketch_accuracy_level(fine),
        functions.euler_sketch_quantile(s, 0.5),
        functions.euler_sketch_quantile(s, org.apache.spark.sql.functions.lit(0.9)),
        functions.euler_sketch_quantiles(s, org.apache.spark.sql.functions.array(
            org.apache.spark.sql.functions.lit(0.0), org.apache.spark.sql.functions.lit(1.0))),
        functions.euler_sketch_accuracy_level(functions.euler_sketch_merge(s, fine)),
        functions.euler_sketch_to_text(functions.euler_sketch_from_text(functions.euler_sketch_to_text(s))))
        .collectAsList().get(0);
    assertEquals(WORKED_TEXT, r.getString(0));
    assertEquals(10L, r.getLong(1));
    assertEquals(0x1.47ab48ae45954p-7, r.getDouble(2));
    assertEquals(6, r.getInt(3));
    assertEquals(0x1.028f56915c8b3p0, r.getDouble(4));
    assertEquals(0x1.0d1ca86cd2899p0, r.getDouble(5));
    assertEquals(Arrays.asList(-0x1.81b9df7eeaed8p0, 0x1.fe5d9bc37e8dp0), r.getList(6));
    assertEquals(5, r.getInt(7));
    assertEquals(WORKED_TEXT, r.getString(8));

    Row merged = sketches.select(s).union(sketches.select(s))
        .agg(functions.euler_sketch_merge_agg(s).as("m"))
        .select(functions.euler_sketch_count(org.apache.spark.sql.functions.col("m")))
        .collectAsList().get(0);
    assertEquals(20L, merged.getLong(0));
    assertFalse(sketches.isEmpty());
  }
}
