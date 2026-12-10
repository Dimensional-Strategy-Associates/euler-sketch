package com.dimensionalstrategy.eulersketch.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

/** Runs the documentation's Java example and pins what it prints. */
class QuickStartTest {
  @Test
  void theQuickStartExampleRunsAndPrintsWhatThePageShows() throws Exception {
    PrintStream original = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setOut(new PrintStream(captured, true, "UTF-8"));
    try {
      QuickStart.main(new String[0]);
    } finally {
      System.setOut(original);
    }
    String[] lines = captured.toString("UTF-8").trim().split("\\r?\\n");
    assertEquals(3, lines.length);
    // Java 8 and later Java versions can print the last digits of a double differently.
    assertTrue(lines[0].startsWith("1002 values, median 247.13877"), lines[0]);
    assertTrue(lines[1].startsWith("share at or below 100: 0.19960079840319"), lines[1]);
    assertEquals("2004 values after the merge, 109 bytes, 148 characters of text", lines[2]);
  }
}
