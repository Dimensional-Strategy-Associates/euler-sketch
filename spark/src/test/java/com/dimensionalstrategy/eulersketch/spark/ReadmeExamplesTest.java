package com.dimensionalstrategy.eulersketch.spark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.analysis.FunctionRegistry;
import org.junit.jupiter.api.Test;

/**
 * Runs the Scala examples that spark/README.md shows. They are in the Scala test source
 * {@code docs/ReadmeExamples.scala}, and are found by name so that this test does not depend on
 * which of the two compilers runs first.
 */
class ReadmeExamplesTest {
  private static final String EXAMPLES =
      "com.dimensionalstrategy.eulersketch.spark.docs.ReadmeExamples";

  @Test
  void theRegisterExampleAddsTheFunctions() throws Exception {
    // A second session with its function registry emptied stands in for one started without
    // the extension.
    SparkSession bare = SparkTestSession.get().newSession();
    Object state = bare.getClass().getMethod("sessionState").invoke(bare);
    ((FunctionRegistry) state.getClass().getMethod("functionRegistry").invoke(state)).clear();
    String query = "SELECT euler_sketch_count(euler_sketch_from_text('AQAQ'))";
    assertThrows(Exception.class, () -> bare.sql(query).collectAsList());

    Method register = Class.forName(EXAMPLES).getMethod("register", SparkSession.class);
    register.invoke(null, bare);
    assertEquals(0L, bare.sql(query).collectAsList().get(0).getLong(0));
  }

  @Test
  @SuppressWarnings("unchecked")
  void theDataFrameExampleRuns() throws Exception {
    SparkSession spark = SparkTestSession.get();
    Dataset<Row> requests = spark.sql(
        "SELECT CAST(id % 3 AS INT) AS day, 20D + pmod(id * 7919, 1000) / 2D AS latency_ms "
            + "FROM range(0, 3000)");
    Method example = Class.forName(EXAMPLES).getMethod("dataFrameApi", Dataset.class);
    Dataset<Row>[] results = (Dataset<Row>[]) example.invoke(null, requests);

    assertEquals(3, results.length);
    assertEquals(3, results[0].count());
    // The second sketch was built at accuracy level 8.
    Dataset<Row> level = results[1].selectExpr("euler_sketch_accuracy_level(sketch)");
    assertEquals(8, level.collectAsList().get(0).getInt(0));
    for (Row row : results[2].collectAsList()) {
      double p99 = row.getDouble(0);
      assertTrue(Math.abs(p99 - 514.5) <= 0.01 * 514.5 + 1, String.valueOf(p99));
    }
  }
}
