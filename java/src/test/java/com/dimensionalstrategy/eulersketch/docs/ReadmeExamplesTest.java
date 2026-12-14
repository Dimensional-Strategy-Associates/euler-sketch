package com.dimensionalstrategy.eulersketch.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Runs the Java examples that README.md and java/README.md show. */
class ReadmeExamplesTest {
  @Test
  void theRootReadmeExampleRuns() {
    double[] latencies = new double[1000];
    for (int i = 0; i < latencies.length; i++) {
      latencies[i] = 20 + i * 0.5;
    }
    // The example merges the sketch with a decoded copy of itself.
    assertEquals(2000, ReadmeExamples.rootReadme(latencies).count());
  }

  @Test
  void theJavaReadmeExampleRuns() {
    assertEquals(3, ReadmeExamples.javaReadme().count());
  }
}
