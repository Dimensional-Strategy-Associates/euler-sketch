package com.dimensionalstrategy.eulersketch.spark;

import org.apache.spark.sql.SparkSession;

/** One local Spark session for the whole test run, set up the way the README tells users to. */
final class SparkTestSession {
  private static SparkSession session;

  private SparkTestSession() {}

  static synchronized SparkSession get() {
    if (session == null) {
      session = SparkSession.builder()
          .master("local[4]")
          .appName("eulersketch-tests")
          .config("spark.sql.extensions", EulerSketchExtensions.class.getName())
          .config("spark.ui.enabled", "false")
          .config("spark.sql.shuffle.partitions", "4")
          .config("spark.driver.bindAddress", "127.0.0.1")
          .config("spark.driver.host", "127.0.0.1")
          // Tables the documentation examples create go under target/, never into the sources.
          .config("spark.sql.warehouse.dir", new java.io.File("target/spark-warehouse").getAbsolutePath())
          .getOrCreate();
      session.sparkContext().setLogLevel("OFF");
    }
    return session;
  }

  /** The error code of a failed query: the plugin's exception if one caused it, else from the text. */
  static String errorCode(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof EulerSketchFunctionException) {
        return ((EulerSketchFunctionException) t).code();
      }
    }
    // Errors found while the query is analysed carry the code at the end of their message.
    for (Throwable t = failure; t != null; t = t.getCause()) {
      String message = String.valueOf(t.getMessage());
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile("euler_(?:sketch|approx)_\\w+[^\\n]*\\(([a-z_]+)\\)").matcher(message);
      if (m.find()) {
        return m.group(1);
      }
    }
    return null;
  }
}
