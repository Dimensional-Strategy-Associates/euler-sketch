package com.dimensionalstrategy.eulersketch.spark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.spark.sql.Column;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.functions;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.Test;

/**
 * Runs the engine suite in {@code conformance/v1/engine/} through Spark SQL, as
 * docs/CONFORMANCE.md asks of every engine: each case is a real query, every result is compared
 * bit for bit, and nothing is skipped.
 *
 * <p>Each aggregate case runs three times: in one partition, spread over four so that partial
 * sketches merge across a shuffle, and in reverse row order over three. Each scalar case runs
 * twice: with its arguments in a table, and as literals, which Spark evaluates while optimizing.
 *
 * <p>The files are read with Jackson, which Spark itself brings.
 */
class EngineConformanceTest {
  /** Maven runs tests from the spark/ module directory. */
  private static final Path ENGINE_DIR = Paths.get("..", "conformance", "v1", "engine");
  private static final Pattern DECIMAL = Pattern.compile("decimal\\((\\d+),(\\d+)\\)");

  private final SparkSession spark = SparkTestSession.get();

  @Test
  void sparkPassesEveryEngineCase() throws IOException {
    List<Path> files;
    try (Stream<Path> s = Files.list(ENGINE_DIR)) {
      files = s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted()
          .collect(Collectors.toList());
    }
    assertTrue(!files.isEmpty(), "no case files in " + ENGINE_DIR);
    Set<String> ids = new HashSet<>();
    int count = 0;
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
        if ("aggregate".equals(c.get("op"))) {
          assertEquals(keys(c, "type", "values", "accuracy_level", "q", "q_rows"), c.keySet(), id);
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
    System.out.println("conformance: " + count + " engine cases passed on Spark " + spark.version());
    assertTrue(count > 0);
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
    String type = (String) c.get("type");
    List<?> values = (List<?>) c.get("values");
    boolean hasLevel = c.containsKey("accuracy_level");
    Object level = c.get("accuracy_level");

    // The one-call percentiles take q, or an array of q, between the value and the level.
    boolean percentile = function.startsWith("euler_approx_percentile");
    boolean several = function.equals("euler_approx_percentiles");
    assertEquals(percentile, c.containsKey("q") != c.containsKey("q_rows"), id);
    List<?> qRows = (List<?>) c.get("q_rows");

    List<Row> rows = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      Integer rowLevel = level instanceof List ? Integer.valueOf((String) ((List<?>) level).get(i)) : null;
      Object rowQ = qRows == null ? null : several ? doubles(qRows.get(i)) : parseDouble((String) qRows.get(i));
      rows.add(RowFactory.create(i, value(type, values.get(i)), rowLevel, rowQ));
    }
    StructType schema = new StructType(new StructField[] {
      DataTypes.createStructField("i", DataTypes.IntegerType, false),
      DataTypes.createStructField("v", sparkType(type), true),
      DataTypes.createStructField("lvl", DataTypes.IntegerType, true),
      DataTypes.createStructField("q",
          several ? DataTypes.createArrayType(DataTypes.DoubleType, true) : DataTypes.DoubleType, true)
    });

    // Each way of writing q, then each way of writing the level.
    List<String> starts = new ArrayList<>();
    if (!percentile) {
      starts.add(function + "(v");
    } else if (qRows != null) {
      starts.add(function + "(v, q");
    } else if (c.get("q") == null) {
      starts.add(function + "(v, NULL");
      starts.add(function + "(v, CAST(NULL AS " + (several ? "ARRAY<DOUBLE>" : "DOUBLE") + ")");
    } else if (several) {
      StringBuilder array = new StringBuilder("array(");
      for (Object q : (List<?>) c.get("q")) {
        array.append(array.length() > 6 ? ", " : "").append(sqlDouble(q));
      }
      starts.add(function + "(v, " + array + ")");
    } else {
      starts.add(function + "(v, " + sqlDouble(c.get("q")));
    }
    List<String> calls = new ArrayList<>();
    for (String start : starts) {
      if (!hasLevel) {
        calls.add(start + ")");
      } else if (level == null) {
        calls.add(start + ", NULL)");
        calls.add(start + ", CAST(NULL AS INT))");
      } else if (level instanceof List) {
        calls.add(start + ", lvl)");
      } else {
        calls.add(start + ", " + level + ")");
      }
    }
    String resultKind = several ? "doubles" : percentile ? "double" : "sketch";

    List<Row> reversed = new ArrayList<>(rows);
    Collections.reverse(reversed);
    List<Dataset<Row>> layouts = Arrays.asList(
        spark.createDataFrame(rows, schema).coalesce(1),
        spark.createDataFrame(rows, schema).repartition(4, functions.col("i")),
        spark.createDataFrame(reversed, schema).repartition(3));
    for (String call : calls) {
      for (int layout = 0; layout < layouts.size(); layout++) {
        String what = id + " [" + call + ", layout " + layout + "]";
        Dataset<Row> query = null;
        try {
          query = layouts.get(layout).selectExpr(call + " AS r");
        } catch (Exception e) {
          checkError(what, expect, e);
          continue;
        }
        check(what, expect, query, resultKind);
      }
    }
  }

  /** A double as SQL text that Spark reads back to the same bits; a NULL element is NULL. */
  private static String sqlDouble(Object q) {
    if (q == null) {
      return "CAST(NULL AS DOUBLE)";
    }
    double v = parseDouble((String) q);
    if (Double.isNaN(v)) {
      return "double('NaN')";
    }
    return Double.isInfinite(v) ? "double('" + (v > 0 ? "" : "-") + "Infinity')" : "double('" + v + "')";
  }

  private static List<Double> doubles(Object array) {
    if (array == null) {
      return null;
    }
    List<Double> out = new ArrayList<>();
    for (Object q : (List<?>) array) {
      out.add(q == null ? null : parseDouble((String) q));
    }
    return out;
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
      case "rank_bounds": return new String[] {"sketch", "double", "struct:lower,upper"};
      case "count_between_bounds": return new String[] {"sketch", "double", "double", "bigints:lower,upper"};
      case "quantile_with_bounds":
        return new String[] {"sketch", "double", "struct:value,value_lower,value_upper,rank_lower,rank_upper"};
      case "sum_with_bounds": return new String[] {"sketch", "struct:value,lower,upper"};
      case "mean_with_bounds": return new String[] {"sketch", "struct:value,lower,upper"};
      case "ab_mann_whitney":
        return new String[] {"sketch", "sketch", "struct:probability,probability_lower,probability_upper,p_value"};
      case "ab_threshold_test":
        return new String[] {"sketch", "sketch", "double", "struct:share_a,share_b,p_value"};
      default:
        throw new AssertionError("unknown function euler_sketch_" + kind);
    }
  }

  private static DataType sparkType(String type) {
    switch (type) {
      case "tinyint": return DataTypes.ByteType;
      case "smallint": return DataTypes.ShortType;
      case "integer": return DataTypes.IntegerType;
      case "bigint": return DataTypes.LongType;
      case "real": return DataTypes.FloatType;
      case "double": return DataTypes.DoubleType;
      case "sketch": return DataTypes.BinaryType;
      default:
        Matcher m = DECIMAL.matcher(type);
        assertTrue(m.matches(), "unknown type " + type);
        return DataTypes.createDecimalType(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }
  }

  private static Object value(String type, Object v) {
    if (v == null) {
      return null;
    }
    String text = (String) v;
    switch (type) {
      case "tinyint": return Byte.valueOf(text);
      case "smallint": return Short.valueOf(text);
      case "integer": return Integer.valueOf(text);
      case "bigint": return Long.valueOf(text);
      case "real": return (float) parseDouble(text);
      case "double": return parseDouble(text);
      case "sketch": return parseBytes(text);
      default: return new BigDecimal(text);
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

    // The arguments as Java values and their Spark types.
    List<Object> javaArgs = new ArrayList<>();
    List<StructField> fields = new ArrayList<>();
    StringBuilder names = new StringBuilder();
    for (int i = 0; i < args.size(); i++) {
      Object a = args.get(i);
      DataType type;
      Object value;
      switch (signature[i]) {
        case "text":
          type = DataTypes.StringType;
          value = a;
          break;
        case "double":
          type = DataTypes.DoubleType;
          value = a == null ? null : parseDouble((String) a);
          break;
        case "doubles":
          type = DataTypes.createArrayType(DataTypes.DoubleType, true);
          value = doubles(a);
          break;
        default:
          type = DataTypes.BinaryType;
          value = a == null ? null : parseBytes((String) a);
      }
      javaArgs.add(value);
      fields.add(DataTypes.createStructField("a" + i, type, true));
      names.append(i == 0 ? "" : ", ").append("a").append(i);
    }

    // 1. Arguments from a table.
    Dataset<Row> table = spark.createDataFrame(
        Collections.singletonList(RowFactory.create(javaArgs.toArray())),
        new StructType(fields.toArray(new StructField[0])));
    String call = function + "(" + names + ")";
    check(id + " [columns]", expect, table.selectExpr(call + " AS r"), resultKind);

    // 2. Arguments as literals. A NULL is an untyped NULL, and an empty array has no element type.
    Column[] literals = new Column[javaArgs.size()];
    for (int i = 0; i < literals.length; i++) {
      Object v = javaArgs.get(i);
      if (v instanceof List) {
        List<?> qs = (List<?>) v;
        Column[] elements = new Column[qs.size()];
        for (int j = 0; j < elements.length; j++) {
          elements[j] = qs.get(j) == null ? functions.lit(null).cast("double") : functions.lit(qs.get(j));
        }
        literals[i] = functions.array(elements);
      } else {
        literals[i] = functions.lit(v);
      }
    }
    String what = id + " [literals]";
    Dataset<Row> query;
    try {
      query = spark.range(1).select(functions.call_function(function, literals).as("r"));
    } catch (Exception e) {
      checkError(what, expect, e);
      return;
    }
    check(what, expect, query, resultKind);
  }

  // ------------------------------------------------------------------ comparing

  private static void check(String what, Map<?, ?> expect, Dataset<Row> query, String kind) {
    List<Row> rows;
    try {
      rows = query.collectAsList();
    } catch (Exception e) {
      checkError(what, expect, e);
      return;
    }
    if (expect.containsKey("error")) {
      fail(what + ": expected error " + expect.get("error") + " but got " + rows);
    }
    assertEquals(1, rows.size(), what);
    Row row = rows.get(0);
    Object want = expect.get("result");
    if (want == null) {
      assertTrue(row.isNullAt(0), what + ": expected NULL, got " + row);
      return;
    }
    assertTrue(!row.isNullAt(0), what + ": got NULL, expected " + want);
    switch (kind) {
      case "sketch":
        assertEquals(want, formatBytes((byte[]) row.get(0)), what);
        break;
      case "double":
        assertEquals(want, Double.toHexString(row.getDouble(0)), what);
        break;
      case "doubles": {
        List<Object> got = new ArrayList<>();
        for (Object v : row.getList(0)) {
          got.add(v == null ? null : Double.toHexString((Double) v));
        }
        assertEquals(want, got, what);
        break;
      }
      case "bigint":
        assertEquals(want, Long.toString(row.getLong(0)), what);
        break;
      case "integer":
        assertEquals(want, Integer.toString(row.getInt(0)), what);
        break;
      case "text":
        assertEquals(want, row.getString(0), what);
        break;
      default: {
        // A struct: the spec's field names in order, doubles by their bits or whole numbers.
        String[] names = kind.substring(kind.indexOf(':') + 1).split(",");
        Row struct = row.getStruct(0);
        assertEquals(Arrays.asList(names), Arrays.asList(struct.schema().fieldNames()), what);
        Map<String, Object> got = new LinkedHashMap<>();
        for (int i = 0; i < names.length; i++) {
          got.put(names[i], struct.isNullAt(i) ? null
              : kind.startsWith("bigints") ? Long.toString(struct.getLong(i))
              : Double.toHexString(struct.getDouble(i)));
        }
        assertEquals(want, got, what);
      }
    }
  }

  private static void checkError(String what, Map<?, ?> expect, Exception e) {
    if (!expect.containsKey("error")) {
      throw new AssertionError(what + ": expected " + expect + " but the query failed", e);
    }
    assertEquals(expect.get("error"), SparkTestSession.errorCode(e), what + ": " + e);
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

  static byte[] parseBytes(String hex) {
    String[] parts = hex.split(" ");
    byte[] out = new byte[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = (byte) Integer.parseInt(parts[i], 16);
    }
    return out;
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
