package com.dimensionalstrategy.eulersketch.spark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.Test;

/**
 * Runs every Spark SQL example in the documentation, so the docs cannot drift from the code.
 *
 * <p>An example is a fenced block whose first line is {@code ```sql spark}. The blocks of one
 * page run in order in one session, each page starting with no tables. A {@code ```text} block
 * straight after an example is the result of its last statement, in the layout {@link #render}
 * writes, and must match exactly. A block opened with {@code ```sql spark error} must fail in its
 * last statement, with the error code that the following {@code ```text} block names.
 *
 * <p>{@code -Ddocs.record=true} writes the results into the pages instead of comparing them.
 * {@code docs/check_examples.py} describes the whole scheme and checks the other languages.
 */
class DocExamplesTest {
  private static final String FENCE = "```";

  @Test
  void everySparkExampleInTheDocsRuns() throws IOException {
    Path root = new File(System.getProperty("user.dir")).getAbsoluteFile().toPath().getParent();
    assertTrue(Files.isDirectory(root.resolve("docs")), "the repository root was not found");
    boolean record = Boolean.getBoolean("docs.record");
    List<Path> pages = new ArrayList<>();
    collect(root.resolve("docs"), pages);
    pages.add(root.resolve("README.md"));
    pages.add(root.resolve("spark").resolve("README.md"));
    Collections.sort(pages);
    int examples = 0;
    List<String> failures = new ArrayList<>();
    for (Path page : pages) {
      examples += runPage(root, page, record, failures);
    }
    System.out.println("Spark documentation examples run: " + examples);
    assertTrue(examples > 0, "no Spark examples were found in the docs");
    if (!failures.isEmpty()) {
      fail(failures.size() + " documentation example(s) failed:\n" + String.join("\n", failures));
    }
  }

  private static void collect(Path dir, List<Path> out) throws IOException {
    File[] files = dir.toFile().listFiles();
    if (files == null) {
      return;
    }
    Arrays.sort(files);
    for (File f : files) {
      if (f.isDirectory()) {
        collect(f.toPath(), out);
      } else if (f.getName().endsWith(".md")) {
        out.add(f.toPath());
      }
    }
  }

  private static int runPage(Path root, Path page, boolean record, List<String> failures)
      throws IOException {
    List<String> lines =
        new ArrayList<>(Files.readAllLines(page, StandardCharsets.UTF_8));
    SparkSession spark = SparkTestSession.get();
    boolean fresh = false;
    boolean changed = false;
    int examples = 0;
    String name = root.relativize(page).toString().replace('\\', '/');
    for (int i = 0; i < lines.size(); i++) {
      String info = lines.get(i).trim();
      if (!info.equals(FENCE + "sql spark") && !info.equals(FENCE + "sql spark error")) {
        continue;
      }
      boolean wantError = info.endsWith("error");
      int end = closing(lines, i + 1);
      String sql = String.join("\n", lines.subList(i + 1, end));
      // The result block, if the next thing after one blank line is a text block.
      int textStart = -1;
      int textEnd = -1;
      if (end + 2 < lines.size() && lines.get(end + 1).trim().isEmpty()
          && lines.get(end + 2).trim().equals(FENCE + "text")) {
        textStart = end + 2;
        textEnd = closing(lines, textStart + 1);
      }
      if (!fresh) {
        reset(spark);
        fresh = true;
      }
      examples++;
      String where = name + ":" + (i + 1);
      List<String> statements = statements(sql);
      String actual = null;
      Throwable error = null;
      try {
        for (int s = 0; s < statements.size(); s++) {
          Dataset<Row> result = spark.sql(statements.get(s));
          if (s == statements.size() - 1) {
            actual = render(result);
          } else {
            result.collect();
          }
        }
      } catch (Throwable t) {
        error = t;
      }
      if (wantError) {
        if (error == null) {
          failures.add(where + ": expected an error, and the example ran");
        } else if (textStart >= 0) {
          String expected = String.join("\n", lines.subList(textStart + 1, textEnd)).trim();
          String code = String.valueOf(SparkTestSession.errorCode(error));
          if (!expected.equals(code)) {
            failures.add(where + ": expected the error " + expected + ", got " + code + ": " + error);
          }
        }
      } else if (error != null) {
        failures.add(where + ": " + error);
      } else if (textStart >= 0) {
        List<String> actualLines = Arrays.asList(actual.split("\n", -1));
        if (record) {
          List<String> old = new ArrayList<>(lines.subList(textStart + 1, textEnd));
          if (!old.equals(actualLines)) {
            lines.subList(textStart + 1, textEnd).clear();
            lines.addAll(textStart + 1, actualLines);
            changed = true;
          }
        } else {
          String expected = String.join("\n", lines.subList(textStart + 1, textEnd));
          if (!expected.equals(actual)) {
            failures.add(where + ": the result differs from the page.\n--- page\n" + expected
                + "\n--- Spark\n" + actual);
          }
        }
      }
      i = end;
    }
    if (fresh) {
      reset(spark);
    }
    if (changed) {
      Files.write(page, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
      System.out.println("Recorded results in " + name);
    }
    return examples;
  }

  private static int closing(List<String> lines, int from) {
    for (int i = from; i < lines.size(); i++) {
      if (lines.get(i).trim().equals(FENCE)) {
        return i;
      }
    }
    throw new IllegalStateException("a fenced block is not closed");
  }

  /** Splits a block at semicolons that end a line, dropping comment-only and empty parts. */
  static List<String> statements(String sql) {
    List<String> out = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String line : sql.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.endsWith(";")) {
        current.append(line, 0, line.lastIndexOf(';')).append('\n');
        add(out, current.toString());
        current.setLength(0);
      } else {
        current.append(line).append('\n');
      }
    }
    add(out, current.toString());
    return out;
  }

  private static void add(List<String> out, String statement) {
    for (String line : statement.split("\n")) {
      String t = line.trim();
      if (!t.isEmpty() && !t.startsWith("--")) {
        out.add(statement.trim());
        return;
      }
    }
  }

  /** Drops every table and view, so each page starts from nothing. */
  private static void reset(SparkSession spark) throws IOException {
    for (Row t : spark.sql("SHOW TABLES").collectAsList()) {
      String table = t.getString(1);
      if (t.getBoolean(2)) {
        spark.sql("DROP VIEW IF EXISTS " + table);
      } else {
        spark.sql("DROP TABLE IF EXISTS " + table);
      }
    }
    deleteChildren(new File("target/spark-warehouse"));
  }

  private static void deleteChildren(File dir) {
    File[] files = dir.listFiles();
    if (files == null) {
      return;
    }
    for (File f : files) {
      deleteChildren(f);
      f.delete();
    }
  }

  /** A result as text: a line of column names, then one line per row, cells joined by " | ". */
  static String render(Dataset<Row> result) {
    StringBuilder out = new StringBuilder(String.join(" | ", result.columns()));
    for (Row row : result.collectAsList()) {
      out.append('\n');
      for (int c = 0; c < row.size(); c++) {
        if (c > 0) {
          out.append(" | ");
        }
        out.append(cell(row.get(c)));
      }
    }
    return out.toString();
  }

  /**
   * One value as text, the same way in every engine's checker: doubles to 6 significant digits
   * (half-even on the exact value), whole numbers and text as they are, NULL as NULL, arrays in
   * square brackets, structs in round brackets and binary values as their length.
   */
  static String cell(Object v) {
    if (v == null) {
      return "NULL";
    }
    if (v instanceof Double || v instanceof Float) {
      double d = ((Number) v).doubleValue();
      if (Double.isNaN(d) || Double.isInfinite(d)) {
        return String.valueOf(d);
      }
      if (d == 0) {
        return "0";
      }
      BigDecimal rounded = new BigDecimal(d).round(new MathContext(6, RoundingMode.HALF_EVEN));
      String text = rounded.stripTrailingZeros().toPlainString();
      return text;
    }
    if (v instanceof BigDecimal) {
      return ((BigDecimal) v).toPlainString();
    }
    if (v instanceof byte[]) {
      return "<" + ((byte[]) v).length + " bytes>";
    }
    if (v instanceof Row) {
      Row r = (Row) v;
      List<String> parts = new ArrayList<>();
      for (int i = 0; i < r.size(); i++) {
        parts.add(cell(r.get(i)));
      }
      return "(" + String.join(", ", parts) + ")";
    }
    if (v instanceof scala.collection.Seq) {
      List<String> parts = new ArrayList<>();
      scala.collection.Iterator<?> it = ((scala.collection.Seq<?>) v).iterator();
      while (it.hasNext()) {
        parts.add(cell(it.next()));
      }
      return "[" + String.join(", ", parts) + "]";
    }
    return String.valueOf(v);
  }

  @Test
  void cellsRenderTheSameWayEverywhere() {
    assertEquals("48.2", cell(48.2));
    assertEquals("0.00999967", cell(0.009999666680000756));
    assertEquals("1010000", cell(1010000.0));
    assertEquals("1234570", cell(1234567.0));
    assertEquals("1234567", cell(1234567L));
    assertEquals("0", cell(0.0));
    assertEquals("NULL", cell(null));
    assertEquals("0.000000123457", cell(1.234567e-7));
  }
}
