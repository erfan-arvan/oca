package edu.njit.jerse.oca.inject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.njit.jerse.oca.model.InvariantRecord;
import edu.njit.jerse.oca.model.InvariantSpec;
import edu.njit.jerse.oca.model.ProgramElementId;
import edu.njit.jerse.oca.model.ProgramPointImpl;
import edu.njit.jerse.oca.model.ProgramPointKind;
import edu.njit.jerse.oca.results.LogParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs instrumented code in child JVMs and checks which results the guards record. */
public class GuardRuntimeTest {

  @TempDir Path tmp;

  private Path src;
  private Path classes;
  private Path shm;
  private Path sidecars;

  @BeforeEach
  void setUp() throws IOException {
    src = Files.createDirectories(tmp.resolve("src"));
    classes = Files.createDirectories(tmp.resolve("classes"));
    shm = tmp.resolve("shm");
    sidecars = tmp.resolve("sidecars");
  }

  // ---- Falsifications without a shm directory ----

  @Test
  public void sidecarReportsFalsificationWithoutShmDir() throws Exception {
    UUID wrong = UUID.randomUUID();
    UUID right = UUID.randomUUID();
    instrumentChecker(entry(wrong, "n < 3"), entry(right, "n > 0"));

    run(null, "1", "5");

    Path log = mergedSidecars();
    assertEquals(java.util.Set.of(wrong), LogParser.readFalsifiedIds(log));
    assertEquals(java.util.Set.of(wrong, right), LogParser.readExecutedIds(log));
  }

  @Test
  public void sidecarReportsFalsificationWhenShmDirIsUnusable() throws Exception {
    UUID wrong = UUID.randomUUID();
    instrumentChecker(entry(wrong, "n < 3"));
    Path notADirectory = Files.writeString(tmp.resolve("file"), "x");

    run(notADirectory, "1", "5");

    assertEquals(java.util.Set.of(wrong), LogParser.readFalsifiedIds(mergedSidecars()));
  }

  // ---- Several JVMs in one run ----

  @Test
  public void laterJvmStillEvaluatesInvariantsThatHeldEarlier() throws Exception {
    UUID wrong = UUID.randomUUID();
    UUID right = UUID.randomUUID();
    instrumentChecker(entry(wrong, "n < 3"), entry(right, "n > 0"));

    run(shm, "1");
    assertEquals(java.util.Set.of(), LogParser.readFalsifiedIdsFromShm(shm));
    run(shm, "5");

    assertEquals(java.util.Set.of(wrong), LogParser.readFalsifiedIdsFromShm(shm));
    assertEquals(java.util.Set.of(wrong, right), LogParser.readExecutedIdsFromShm(shm));
  }

  // ---- Nested evaluation ----

  @Test
  public void invariantReachedOnlyDuringNestedEvaluationIsNotExecuted() throws Exception {
    UUID outer = UUID.randomUUID();
    UUID inner = UUID.randomUUID();
    instrumentChecker(entry(outer, "accepts(n)"), entry(inner, "n < 0", "accepts(int):boolean"));

    run(shm, "1");

    assertEquals(java.util.Set.of(outer), LogParser.readExecutedIdsFromShm(shm));
    assertEquals(java.util.Set.of(), LogParser.readFalsifiedIdsFromShm(shm));
  }

  // ---- Hang diagnosis ----

  @Test
  public void shmNamesTheMostRecentlyEvaluatedInvariant() throws Exception {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    instrumentChecker(entry(first, "n > 0"), entry(second, "n < 9"));

    run(shm, "1");

    // Guards run in source order, whichever order they were injected in.
    String code = Files.readString(src.resolve("sample").resolve("Checker.java"));
    UUID last = code.indexOf(first.toString()) > code.indexOf(second.toString()) ? first : second;
    assertEquals(java.util.Optional.of(last), LogParser.readLastEvaluatedFromShm(shm));
    assertEquals(java.util.Optional.empty(), LogParser.readCurrentInvariantFromShm(shm));

    LogParser.clearEvaluationMarkers(shm);
    assertEquals(java.util.Optional.empty(), LogParser.readLastEvaluatedFromShm(shm));
  }

  // ---- helpers ----

  private static InvariantRecord entry(UUID id, String expr) {
    return entry(id, expr, "check(int):void");
  }

  private static InvariantRecord entry(UUID id, String expr, String signature) {
    ProgramElementId element =
        ProgramElementId.forMethod("sample", "Checker", "", "sample/Checker.java", signature);
    return new InvariantRecord(
        id,
        new InvariantSpec(expr, "", Map.of()),
        new ProgramPointImpl(element, ProgramPointKind.METHOD_ENTRY),
        "sample/Checker.java",
        Instant.now());
  }

  /** Instruments and compiles a class whose main method passes each argument to check(int). */
  private void instrumentChecker(InvariantRecord... records) throws Exception {
    Path checker = Files.createDirectories(src.resolve("sample")).resolve("Checker.java");
    Files.writeString(
        checker,
        """
        package sample;
        public class Checker {
          public static boolean accepts(int n) { return true; }
          public static void check(int n) { }
          public static void main(String[] args) {
            for (String a : args) check(Integer.parseInt(a));
          }
        }
        """);
    DpRuntimeWriter.write(src);
    new JavaParserInjector(new FileWriteCoordinator()).injectGuards(checker, List.of(records));

    List<String> javac = new ArrayList<>(List.of("javac", "-d", classes.toString()));
    try (Stream<Path> files = Files.walk(src)) {
      files.map(Path::toString).filter(f -> f.endsWith(".java")).forEach(javac::add);
    }
    exec(javac);
  }

  private void run(Path shmDir, String... args) throws Exception {
    List<String> java = new ArrayList<>(List.of("java", "-DDP_INV_DIR=" + sidecars));
    if (shmDir != null) java.add("-DDP_SHM_DIR=" + shmDir);
    java.addAll(List.of("-cp", classes.toString(), "sample.Checker"));
    java.addAll(List.of(args));
    exec(java);
  }

  private static void exec(List<String> command) throws Exception {
    Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, p.waitFor(), output);
  }

  private Path mergedSidecars() throws IOException {
    try (Stream<Path> files = Files.list(sidecars)) {
      List<Path> all = files.collect(Collectors.toList());
      assertTrue(!all.isEmpty(), "no sidecar file was written");
      Path log = tmp.resolve("merged.log");
      StringBuilder sb = new StringBuilder();
      for (Path f : all) sb.append(Files.readString(f));
      return Files.writeString(log, sb);
    }
  }
}
