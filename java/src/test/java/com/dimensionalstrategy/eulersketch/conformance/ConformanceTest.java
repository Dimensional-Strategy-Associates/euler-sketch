package com.dimensionalstrategy.eulersketch.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Runs the shared conformance suite against the Java reference, and checks that the committed
 * case files are exactly what the reference generates.
 *
 * <p>To regenerate the files after adding cases to {@link ConformanceCases}:
 * {@code mvn test -Dconformance.regenerate=true}
 */
class ConformanceTest {
  /** Maven runs tests from the java/ module directory. */
  private static final Path SUITE_DIR = Paths.get("..", "conformance", "v1");
  /** The SQL-level cases that the engine plugins run; see {@link EngineRunner}. */
  private static final Path ENGINE_DIR = SUITE_DIR.resolve("engine");

  @Test
  void committedFilesMatchTheGenerator() throws IOException {
    checkCommitted(SUITE_DIR, ConformanceCases.files());
  }

  @Test
  void committedEngineFilesMatchTheGenerator() throws IOException {
    checkCommitted(ENGINE_DIR, EngineCases.files());
  }

  private static void checkCommitted(Path dir, Map<String, String> generated) throws IOException {
    if (Boolean.getBoolean("conformance.regenerate")) {
      Files.createDirectories(dir);
      for (Map.Entry<String, String> e : generated.entrySet()) {
        Files.write(dir.resolve(e.getKey()), e.getValue().getBytes(StandardCharsets.UTF_8));
      }
    }
    Set<String> onDisk;
    try (Stream<Path> s = Files.list(dir)) {
      onDisk = s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json"))
          .collect(Collectors.toCollection(TreeSet::new));
    }
    assertEquals(new TreeSet<>(generated.keySet()), onDisk);
    for (Map.Entry<String, String> e : generated.entrySet()) {
      String committed =
          new String(Files.readAllBytes(dir.resolve(e.getKey())), StandardCharsets.UTF_8);
      assertEquals(e.getValue(), committed,
          e.getKey() + " is stale: run mvn test -Dconformance.regenerate=true");
    }
  }

  @Test
  void engineModelPassesEveryEngineCase() throws IOException {
    int cases = EngineRunner.runDirectory(ENGINE_DIR);
    System.out.println("conformance: " + cases + " engine cases passed");
    assertTrue(cases > 0);
  }

  @Test
  void referencePassesEveryCase() throws IOException {
    int cases = ConformanceRunner.runDirectory(SUITE_DIR);
    System.out.println("conformance: " + cases + " cases passed");
    assertTrue(cases > 0);
  }

  /**
   * Runs case files from one more directory when {@code -Dconformance.extraDir=<directory>} names
   * it. A port's random case generator writes such files with the results the port computed, so
   * this checks the port against the reference on inputs nobody wrote by hand.
   */
  @Test
  void referencePassesExtraCases() throws IOException {
    String extraDir = System.getProperty("conformance.extraDir");
    assumeTrue(extraDir != null && !extraDir.isEmpty(), "no -Dconformance.extraDir given");
    int cases = ConformanceRunner.runDirectory(Paths.get(extraDir));
    System.out.println("conformance: " + cases + " extra cases passed");
    assertTrue(cases > 0);
  }

  @Test
  void generatedFilesSurviveAJsonRoundTrip() {
    for (String content : ConformanceCases.files().values()) {
      assertEquals(content, Json.write(Json.parse(content)));
    }
    for (String content : EngineCases.files().values()) {
      assertEquals(content, Json.write(Json.parse(content)));
    }
  }

  @Test
  void runnerRefusesWhatItDoesNotUnderstand() {
    assertThrows(AssertionError.class, () -> check("{\"id\":\"build/x\",\"op\":\"frobnicate\","
        + "\"note\":\"\",\"expect\":{}}"));
    assertThrows(AssertionError.class, () -> check("{\"id\":\"build/x\",\"op\":\"build\",\"note\":\"\","
        + "\"m\":\"16\",\"values\":[],\"extra\":\"1\",\"expect\":{\"sketch\":\"01 00 10\"}}"));
    assertThrows(AssertionError.class, () -> check("{\"id\":\"build/x\",\"op\":\"build\",\"note\":\"\","
        + "\"m\":\"16\",\"values\":[],\"expect\":{\"sketch\":\"01 00 11\"}}"));
    assertThrows(AssertionError.class, () -> check("{\"id\":\"other/x\",\"op\":\"build\",\"note\":\"\","
        + "\"m\":\"16\",\"values\":[],\"expect\":{\"sketch\":\"01 00 10\"}}"));
    assertThrows(IllegalArgumentException.class, () -> ConformanceRunner.parseDouble("1.5"));
    assertThrows(IllegalArgumentException.class, () -> ConformanceRunner.parseDouble("0x1.80p0"));
    assertThrows(IllegalArgumentException.class, () -> ConformanceRunner.parseInteger("016"));
    assertThrows(IllegalArgumentException.class, () -> ConformanceRunner.parseBytes("01 2A"));
    check("{\"id\":\"build/x\",\"op\":\"build\",\"note\":\"\","
        + "\"m\":\"16\",\"values\":[],\"expect\":{\"sketch\":\"01 00 10\"}}");
  }

  @SuppressWarnings("unchecked")
  private static void check(String json) {
    ConformanceRunner.check("build", (Map<String, Object>) Json.parse(json));
  }
}
