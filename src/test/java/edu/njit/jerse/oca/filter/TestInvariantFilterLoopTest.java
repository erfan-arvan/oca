package edu.njit.jerse.oca.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.njit.jerse.oca.JavaRunner;
import edu.njit.jerse.oca.results.LogParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The test filter must blame an invariant only for a test that fails because of it, and must report
 * the results of a complete run. The "test suite" is a shell script that prints what Maven prints.
 */
class TestInvariantFilterLoopTest {

  private static final int INVARIANTS = 16;

  @TempDir Path tmp;
  private Path project;
  private Path runs;

  @BeforeEach
  void createProject() throws Exception {
    project = Files.createDirectories(tmp.resolve("work/project"));
    runs = tmp.resolve("runs");
    List<String> source = new ArrayList<>();
    for (int i = 0; i < INVARIANTS; i++) {
      source.add("// __DP_INVARIANT_BEGIN__");
      source.add("// " + id(i));
      source.add("// __DP_INVARIANT_END__");
    }
    Files.write(Files.createDirectories(project.resolve("src")).resolve("A.java"), source);
  }

  private static UUID id(int i) {
    return new UUID(0, i);
  }

  /** Writes the suite. "on 3" is true if invariant 3 is enabled, "fail C m" fails test C.m. */
  private Path suite(String... tests) throws IOException {
    List<String> lines = new ArrayList<>();
    lines.add("echo run >> '" + runs + "'; exit=0");
    lines.add("hex() { printf '00000000-0000-0000-0000-%012x' \"$1\"; }");
    lines.add("on() { ! grep -q \"$(hex \"$1\")\" \"$DP_DISABLED_FILE\" 2>/dev/null; }");
    lines.add("mkdir -p \"$DP_SHM_DIR/ex\"");
    // eval <from> <to>: evaluates these invariants
    lines.add(
        "eval_() { for i in $(seq $1 $2); do if on $i; then touch \"$DP_SHM_DIR/ex/$(hex $i)\"; fi;"
            + " done; sleep 0.1; }");
    lines.add(
        "fail() { exit=1;"
            + " echo \"[ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 1 s"
            + " <<< FAILURE! -- in p.$1\";"
            + " echo \"[ERROR] p.$1.$2 -- Time elapsed: 0.01 s <<< FAILURE!\"; }");
    lines.addAll(List.of(tests));
    lines.add("exit $exit");
    return Files.write(tmp.resolve("suite.sh"), lines);
  }

  private TestInvariantFilter.Result filter(Path script, Set<UUID> disabled, int maxTrials)
      throws Exception {
    Path shm = Files.createDirectories(tmp.resolve("shm"));
    Path log = tmp.resolve("initial.log");
    Path disabledFile =
        Files.write(tmp.resolve("disabled"), disabled.stream().map(UUID::toString).toList());
    Map<String, Long> times = new HashMap<>();
    JavaRunner.runExternalScript(
        script,
        project,
        "",
        log,
        1,
        0,
        disabledFile,
        shm,
        null,
        m -> times.putIfAbsent(TestFailureLogParser.key(m), System.currentTimeMillis()));
    TestInvariantFilter.Limits limits =
        new TestInvariantFilter.Limits(1, 1, 0, /* maxRounds= */ 20, maxTrials);
    return TestInvariantFilter.run(
        project,
        project.resolve("src"),
        tmp.resolve("no-registry"),
        log,
        shm,
        times,
        script,
        disabled,
        limits);
  }

  private int runCount() throws IOException {
    return Files.readAllLines(runs).size();
  }

  private static Set<UUID> executed(TestInvariantFilter.Result result) {
    assertNotNull(result.finalShmDir);
    return LogParser.readExecutedIdsFromShm(result.finalShmDir);
  }

  @Test
  void failureThatIsNotNewIsIgnoredAndTheInitialResultsStand() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 9", "fail Old broken", "eval_ 10 15"), Set.of(), 100);
    assertEquals(Set.of(), result.removedIds);
    assertNull(result.finalShmDir);
    assertEquals(16, LogParser.readExecutedIdsFromShm(tmp.resolve("shm")).size());
    assertEquals(2, runCount(), "initial run and one run without invariants");
  }

  @Test
  void culpritIsFoundNextToAFailureThatIsNotNew() throws Exception {
    TestInvariantFilter.Result result =
        filter(
            suite("fail Old broken", "eval_ 0 11", "on 9 && fail New checks", "eval_ 12 15"),
            Set.of(),
            100);
    assertEquals(Set.of(id(9)), result.removedIds);
    assertEquals(15, executed(result).size(), "the final run is complete");
    assertFalse(result.incomplete);
  }

  @Test
  void newFailureInAClassThatAlreadyFailedIsNotMissed() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "fail Same broken", "on 5 && fail Same checks"), Set.of(), 100);
    assertEquals(Set.of(id(5)), result.removedIds);
  }

  @Test
  void everyInvariantThatBreaksTheSameTestIsFound() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "{ on 3 || on 13; } && fail New checks"), Set.of(), 100);
    assertEquals(Set.of(id(3), id(13)), result.removedIds);
    assertEquals(0, result.finalExitCode);
  }

  @Test
  void invariantsThatBreakATestOnlyTogetherAreFound() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "on 3 && on 13 && fail New checks"), Set.of(), 100);
    assertEquals(Set.of(id(3), id(13)), result.removedIds);
    assertEquals(0, result.finalExitCode);
  }

  @Test
  void differentTestsAreHandledSeparately() throws Exception {
    TestInvariantFilter.Result result =
        filter(
            suite("eval_ 0 15", "on 8 && fail First checks", "on 12 && fail Second checks"),
            Set.of(),
            100);
    assertEquals(Set.of(id(8), id(12)), result.removedIds);
    assertEquals(0, result.finalExitCode);
  }

  @Test
  void flakyFailureCostsTwoRunsAndDisablesNothing() throws Exception {
    TestInvariantFilter.Result result =
        filter(
            suite("eval_ 0 15", "[ $(wc -l < '" + runs + "') = 1 ] && fail Flaky sometimes"),
            Set.of(),
            100);
    assertEquals(Set.of(), result.removedIds);
    assertNull(result.finalShmDir);
    assertEquals(3, runCount());
    assertTrue(result.report.stream().anyMatch(line -> line.contains("flaky")));
  }

  @Test
  void disabledInvariantsStayDisabled() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "on 9 && fail New checks"), Set.of(id(2)), 100);
    assertEquals(Set.of(id(9)), result.removedIds);
    Set<UUID> executed = executed(result);
    assertFalse(executed.contains(id(2)));
    assertEquals(14, executed.size());
  }

  @Test
  void searchStopsAtTheTrialLimitButTheTestIsFixed() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "on 3 && on 13 && fail New checks"), Set.of(), 5);
    assertTrue(result.removedIds.containsAll(Set.of(id(3), id(13))));
    assertEquals(0, result.finalExitCode);
    assertTrue(result.report.stream().anyMatch(line -> line.contains("not a minimal set")));
  }

  @Test
  void errorLoggedByAPassingSuiteIsNoFailure() throws Exception {
    TestInvariantFilter.Result result =
        filter(suite("eval_ 0 15", "echo 'expected java.lang.AssertionError'"), Set.of(), 100);
    assertEquals(Set.of(), result.removedIds);
    assertEquals(1, runCount());
  }

  @Test
  void failedTestsAreNamedAsPreciselyAsTheLogAllows() {
    String classLine =
        "[ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 6 s <<< FAILURE!";
    String surefire3 =
        classLine + " -- in p.A\n[ERROR] p.A.m(Object)[1] -- Time elapsed: 0.1 s <<< ERROR!\n";
    String surefire2 = classLine + " - in p.A\n[ERROR] m(p.A)  Time elapsed: 0.1 s  <<< FAILURE!\n";
    assertEquals(
        Set.of("p.A.m(Object)[1]"), TestFailureLogParser.failedTests(surefire3, true).keySet());
    assertEquals(Set.of("m(p.A)"), TestFailureLogParser.failedTests(surefire2, true).keySet());
    assertEquals(
        Set.of("p.A"), TestFailureLogParser.failedTests(classLine + " -- in p.A", true).keySet());
    assertEquals(
        Set.of("A > handles a b() ", "A > c()").stream()
            .map(String::strip)
            .collect(java.util.stream.Collectors.toSet()),
        TestFailureLogParser.failedTests("A > handles a b() FAILED\nA > c() FAILED\n", true)
            .keySet());
  }

  @Test
  void finishedRunIsNoticedAndItsOutputIsComplete() throws Exception {
    Path script = Files.writeString(tmp.resolve("lines.sh"), "seq 1 20000\n");
    Path log = tmp.resolve("lines.log");
    long start = System.nanoTime();
    JavaRunner.runExternalScript(script, project, "", log, 1, 0);
    assertTrue(System.nanoTime() - start < 15_000_000_000L, "does not wait for a fixed time");
    assertTrue(Files.readAllLines(log).contains("20000"));
  }
}
