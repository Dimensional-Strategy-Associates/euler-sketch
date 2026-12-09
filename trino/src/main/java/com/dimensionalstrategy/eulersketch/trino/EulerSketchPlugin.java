package com.dimensionalstrategy.eulersketch.trino;

import io.trino.spi.Plugin;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The Trino plugin: registers the twenty-two SQL functions of docs/SPEC.md,
 * "Engine integration". Sketches are plain VARBINARY values in the one EulerSketch byte format.
 *
 * <p>Trino finds this class through {@code META-INF/services/io.trino.spi.Plugin} when the
 * plugin's folder is in the server's plugin directory.
 */
public final class EulerSketchPlugin implements Plugin {
  @Override
  public Set<Class<?>> getFunctions() {
    return Collections.unmodifiableSet(new LinkedHashSet<Class<?>>(Arrays.asList(
        EulerSketchAggFunction.class,
        EulerSketchAggWithLevelFunction.class,
        EulerSketchMergeAggFunction.class,
        EulerSketchScalarFunctions.class,
        EulerApproxPercentileFunction.class,
        EulerApproxPercentileWithLevelFunction.class,
        EulerApproxPercentilesFunction.class,
        EulerApproxPercentilesWithLevelFunction.class,
        EulerSketchAnalysisFunctions.class)));
  }
}
