package edu.njit.jerse.oca;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import edu.njit.jerse.oca.model.InvariantRecord;
import edu.njit.jerse.oca.model.InvariantSpec;
import edu.njit.jerse.oca.model.ProgramElementId;
import edu.njit.jerse.oca.model.ProgramPointImpl;
import edu.njit.jerse.oca.model.ProgramPointKind;
import edu.njit.jerse.oca.results.InvariantRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A registry record must stay one line and be read back unchanged. */
class RegistryRecordTest {

  private static final String EXPRESSION = "prefix == null || prefix.equals(\"a\\n\") || x > y";

  @TempDir Path dir;

  private static InvariantRecord record() {
    ProgramElementId method =
        ProgramElementId.forMethod("p", "C", "", "p/C.java", "m(String):void");
    return new InvariantRecord(
        UUID.randomUUID(),
        new InvariantSpec(EXPRESSION, "First line.\nSecond \"line\".", Map.of()),
        new ProgramPointImpl(method, ProgramPointKind.METHOD_EXIT),
        "p/C.java",
        Instant.now());
  }

  @Test
  void quotesAndLineBreaksSurviveTheRegistry() throws Exception {
    Path file = dir.resolve("registry.jsonl");
    InvariantRecord record = record();
    new InvariantRegistry(file).append(record);

    assertEquals(1, Files.readAllLines(file).size());
    App.RecordLite read = App.parseRegistryLite(file).get(record.id());
    assertEquals(EXPRESSION, read.expr);
    assertEquals("METHOD_EXIT", read.kind);
    assertEquals(record.point().elementId().toString(), read.element);
  }

  @Test
  void anExpressionWithQuotesIsADuplicateInTheNextRun() {
    Path file = dir.resolve("registry.jsonl");
    new InvariantRegistry(file).append(record());
    assertFalse(new InvariantRegistry(file).appendIfNew(record()));
  }
}
