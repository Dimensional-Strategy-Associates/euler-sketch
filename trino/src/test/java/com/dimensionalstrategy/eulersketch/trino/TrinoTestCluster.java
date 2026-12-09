package com.dimensionalstrategy.eulersketch.trino;

import io.trino.plugin.tpch.TpchPlugin;
import io.trino.testing.DistributedQueryRunner;
import io.trino.testing.MaterializedRow;
import io.trino.testing.TestingSession;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One small Trino cluster for the whole test run: a coordinator and two workers in this JVM,
 * with the plugin installed the way a server installs it, and Trino's built-in TPC-H catalog as
 * a source of rows that are read on every node.
 *
 * <p>Only calls that are the same in every supported Trino version are used here.
 */
final class TrinoTestCluster {
  private static final Pattern CODE = Pattern.compile("\\(([a-z_]+)\\)\\s*$");
  private static DistributedQueryRunner runner;

  private TrinoTestCluster() {}

  static synchronized DistributedQueryRunner get() {
    if (runner == null) {
      try {
        DistributedQueryRunner started =
            DistributedQueryRunner.builder(TestingSession.testSessionBuilder().build())
                .setWorkerCount(2)
                .build();
        started.installPlugin(new EulerSketchPlugin());
        started.installPlugin(new TpchPlugin());
        started.createCatalog("tpch", "tpch", Collections.<String, String>emptyMap());
        runner = started;
        Runtime.getRuntime().addShutdownHook(new Thread(started::close));
      } catch (Exception e) {
        throw new IllegalStateException("could not start the Trino test cluster", e);
      }
    }
    return runner;
  }

  /** Runs a query and returns its rows, each as a list of column values. */
  static List<List<Object>> rows(String sql) {
    List<List<Object>> out = new ArrayList<>();
    for (MaterializedRow row : get().execute(sql).getMaterializedRows()) {
      out.add(row.getFields());
    }
    return out;
  }

  /** The Trino version under test: the build's trino.version, which the test cluster runs. */
  static String version() {
    return System.getProperty("trino.version", "unknown");
  }

  /**
   * The short reason code a failed query carries, such as {@code malformed_sketch}: the plugin
   * ends every message with it in brackets. Null when the failure is not one of the plugin's.
   */
  static String errorCode(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t.getMessage() != null) {
        Matcher m = CODE.matcher(t.getMessage());
        if (m.find() && (t.getMessage().contains("euler_sketch_") || t.getMessage().contains("euler_approx_"))) {
          return m.group(1);
        }
      }
    }
    return null;
  }
}
