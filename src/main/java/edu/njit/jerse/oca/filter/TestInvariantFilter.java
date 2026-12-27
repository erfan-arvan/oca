package edu.njit.jerse.oca.filter;

import edu.njit.jerse.oca.JavaRunner;
import edu.njit.jerse.oca.results.LogParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Disables the invariants that make tests fail, which are taken to have side effects.
 *
 * <p>Input is a complete run of the test suite with all invariants enabled. While that run has a
 * failing test that did not fail before the invariants were added:
 *
 * <ol>
 *   <li>The first time, the suite runs once with every invariant disabled. Tests that also fail in
 *       that run are not caused by an invariant and are ignored from then on.
 *   <li>The suite runs again with the invariants enabled until the test fails again. If it does not
 *       fail again, the test is flaky and is ignored.
 *   <li><a href="https://www.debuggingbook.org/html/DeltaDebugger.html">Delta debugging</a> ({@code
 *       ddmin}) reduces the invariants executed in the last complete run to a 1-minimal set that
 *       makes the test fail. Those executed closest to the failure are tried first.
 *   <li>This set is disabled, and the whole suite runs again. Its results replace the previous
 *       ones. If the test still fails, another invariant breaks it too, and the search repeats for
 *       the invariants that are left.
 * </ol>
 *
 * <p>The results always come from a complete run: only a trial stops early, when the test it is
 * about has failed. A trial selects invariants at run time through {@code DP_DISABLED_FILE}, so
 * nothing is recompiled, and it uses its own copy of the project, so no trial sees files left by
 * another one.
 */
public final class TestInvariantFilter {

  private static final String ONELINE_BEGIN = "/*__DP_ONELINE_BEGIN__*/";
  private static final String ONELINE_END = "/*__DP_ONELINE_END__*/";
  private static final String BLOCK_BEGIN = "__DP_INVARIANT_BEGIN__";
  private static final String BLOCK_END = "__DP_INVARIANT_END__";

  private static final Pattern UUID_PATTERN =
      Pattern.compile(
          "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  /** How often a run that hangs is repeated, with longer limits, before it is given up. */
  private static final int MAX_ATTEMPTS = 5;

  /** Upper bound for the time without output after which a run counts as hung. */
  private static final long MAX_STALE_CHECK_MINUTES = 10L;

  /**
   * Limits of one {@link #run} call.
   *
   * @param timeoutMinutes time limit of one run of the suite, doubled whenever it is exceeded
   * @param maxTimeoutMinutes upper bound for that limit
   * @param staleCheckMinutes time without output after which a run counts as hung, doubled whenever
   *     it is exceeded; 0 disables the check
   * @param maxRounds how many times a set of invariants is searched for and disabled
   * @param maxTrials how many trials one search may take
   */
  public record Limits(
      long timeoutMinutes,
      long maxTimeoutMinutes,
      long staleCheckMinutes,
      int maxRounds,
      int maxTrials) {}

  private final Path projectRoot;
  private final Path script;
  private final Path sessionDir;
  private final Path shmRoot;
  private final Limits limits;
  private final Map<UUID, String> idToMethod;
  private long timeoutMinutes;
  private long staleCheckMinutes;
  private int runCount = 0;

  /** Everything that must not be evaluated any more, including invariants that hung. */
  private final Set<UUID> disabled;

  private final List<String> report = new ArrayList<>();

  private TestInvariantFilter(
      Path projectRoot,
      Path script,
      Path sessionDir,
      Path shmRoot,
      Limits limits,
      Map<UUID, String> idToMethod,
      Set<UUID> alreadyDisabled) {
    this.projectRoot = projectRoot;
    this.script = script;
    this.sessionDir = sessionDir;
    this.shmRoot = shmRoot;
    this.limits = limits;
    this.idToMethod = idToMethod;
    this.timeoutMinutes = limits.timeoutMinutes();
    this.staleCheckMinutes = limits.staleCheckMinutes();
    this.disabled = new LinkedHashSet<>(alreadyDisabled);
  }

  /** Same as the full form, with default limits and nothing disabled yet. */
  static Result run(
      Path injectedProjectRoot,
      Path mainSrcRoot,
      Path registryPath,
      Path initialRunLog,
      Path runnerScript,
      int methodBatchSize,
      long timeoutMinutes,
      long staleCheckMinutes,
      Optional<Map<String, Long>> failureTimes,
      @Nullable Path initialShmDir)
      throws Exception {
    return run(
        injectedProjectRoot,
        mainSrcRoot,
        registryPath,
        initialRunLog,
        initialShmDir,
        failureTimes.orElse(Map.of()),
        runnerScript,
        Set.of(),
        new Limits(timeoutMinutes, timeoutMinutes, staleCheckMinutes, 20, 100));
  }

  /**
   * Finds and disables the invariants that make tests fail.
   *
   * @param injectedProjectRoot root of the project with injected invariants
   * @param mainSrcRoot source root containing instrumented Java files
   * @param registryPath registry mapping invariant IDs to program elements
   * @param initialRunLog log of a complete run of the suite
   * @param initialShmDir directory in which that run recorded the executed invariants, or null to
   *     read them from the log
   * @param failureTimes when each failure of that run was printed, by {@link
   *     TestFailureLogParser#key}, in milliseconds since the epoch
   * @param runnerScript external test runner script
   * @param alreadyDisabled invariants that were disabled in that run, e.g. because they hang
   * @param limits limits for the reruns
   * @return the final results
   * @throws Exception if a run cannot be started
   */
  public static Result run(
      Path injectedProjectRoot,
      Path mainSrcRoot,
      Path registryPath,
      Path initialRunLog,
      @Nullable Path initialShmDir,
      Map<String, Long> failureTimes,
      Path runnerScript,
      Set<UUID> alreadyDisabled,
      Limits limits)
      throws Exception {

    say("===== START TEST-BASED FILTERING =====");
    boolean exitedNonZero = exitedNonZero(initialRunLog);
    SuiteRun initial =
        new SuiteRun(
            initialRunLog,
            initialShmDir,
            JavaRunner.RunResult.NORMAL,
            exitedNonZero ? 1 : 0,
            TestFailureLogParser.failedTests(readIfExists(initialRunLog), exitedNonZero),
            failureTimes);

    if (initial.failures.isEmpty()) {
      say(
          exitedNonZero
              ? "The run failed, but the log names no failing test: nothing to filter"
              : "No failing test: nothing to filter");
      say("===== END TEST-BASED FILTERING =====\n");
      return new Result(
          injectedProjectRoot,
          mainSrcRoot,
          initialRunLog,
          Set.of(),
          List.of(),
          initial.exit,
          null,
          false,
          List.of());
    }

    Path sessionDir =
        Files.createTempDirectory(sessionParentDir(injectedProjectRoot), "test-filter-session-");
    Path shmRoot = resolveShmDir(injectedProjectRoot);
    BlockIndex blocks = scanInvariantBlocks(mainSrcRoot);
    say("logs: " + sessionDir);
    TestInvariantFilter filter =
        new TestInvariantFilter(
            injectedProjectRoot,
            runnerScript,
            sessionDir,
            shmRoot,
            limits,
            readRegistryMethods(registryPath),
            alreadyDisabled);

    SuiteRun last =
        filter.disableCulprits(initial, new HashSet<>(blocks.blocks.keySet()), alreadyDisabled);

    Set<UUID> removed = new LinkedHashSet<>(filter.disabled);
    removed.removeAll(alreadyDisabled);
    say("===== SUMMARY =====");
    filter.report.forEach(line -> say("  " + line));
    say("invariants disabled: " + removed.size() + ", reruns of the suite: " + filter.runCount);

    Path finalProject = freshCopy(injectedProjectRoot, "test-filter-final");
    Path finalMainSrc =
        finalProject.resolve(injectedProjectRoot.relativize(mainSrcRoot)).normalize();
    disableBlocks(blocks, removed, finalMainSrc);
    say("final project: " + finalProject);
    say("final log: " + last.log);
    say("===== END TEST-BASED FILTERING =====\n");

    return new Result(
        finalProject,
        finalMainSrc,
        last.log,
        removed,
        List.copyOf(filter.report),
        last.exit,
        last.log.equals(initialRunLog) ? null : last.shmDir,
        !last.complete(),
        List.of(finalProject, sessionDir, shmRoot));
  }

  /**
   * The loop described at the top of this class.
   *
   * @param initial the complete run with all invariants enabled
   * @param all every injected invariant
   * @param alreadyDisabled invariants that were disabled in {@code initial}
   * @return the last complete run, whose results are final
   */
  private SuiteRun disableCulprits(SuiteRun initial, Set<UUID> all, Set<UUID> alreadyDisabled)
      throws IOException, InterruptedException {
    SuiteRun current = initial;
    Set<UUID> disabledInCurrent = new HashSet<>(alreadyDisabled);

    // Tests that fail without the invariants. Run only if a test fails.
    say(current.failures.size() + " failing test(s); running the suite without invariants");
    SuiteRun baseline = runSuite("baseline", all, null);
    if (!baseline.complete()) {
      report("The suite without invariants did not finish, so no failure can be attributed");
      return current;
    }
    Set<String> ignored = new HashSet<>(baseline.failures.keySet());
    for (String test : current.failures.keySet()) {
      if (ignored.contains(test)) report("Ignored, also fails without invariants: " + test);
    }

    for (int round = 1; ; round++) {
      List<String> newFailures = new ArrayList<>(current.failures.keySet());
      newFailures.removeAll(ignored);
      if (newFailures.isEmpty()) break;
      if (round > limits.maxRounds()) {
        report(
            "WARNING: stopped after "
                + limits.maxRounds()
                + " rounds; still failing: "
                + newFailures);
        break;
      }

      String test = newFailures.get(0);
      say("----- Round " + round + ": " + test + " -----");
      Set<UUID> culprits = findCulprits(current, test);
      if (culprits.isEmpty()) {
        report("Ignored, does not fail again (flaky): " + test);
        ignored.add(test);
        continue;
      }
      for (UUID id : culprits) {
        report("Disabled " + id + " [" + idToMethod.getOrDefault(id, "?") + "], breaks " + test);
      }
      disabled.addAll(culprits);

      Set<UUID> disabledNow = new HashSet<>(disabled);
      SuiteRun next = runSuite("round" + round, disabledNow, null);
      if (!next.complete()) {
        report("WARNING: the suite did not finish without the disabled invariants");
        return next;
      }
      current = next;
      disabledInCurrent = disabledNow;
    }

    // An invariant that hung in a trial is disabled too, so the results must not include it.
    if (!disabledInCurrent.containsAll(disabled)) {
      current = runSuite("final", new HashSet<>(disabled), null);
      if (!current.complete()) report("WARNING: the final run of the suite did not finish");
    }
    return current;
  }

  /**
   * Finds a 1-minimal set of invariants that makes {@code test} fail.
   *
   * @return the set, or an empty set if the test does not fail again with all candidates enabled
   */
  private Set<UUID> findCulprits(SuiteRun run, String test)
      throws IOException, InterruptedException {
    TestFailureLogParser.FailureMatch target = run.failures.get(test);
    List<UUID> candidates = candidates(run, test);
    candidates.removeAll(disabled);
    say(candidates.size() + " candidate(s)");
    if (target == null || candidates.isEmpty()) return Set.of();

    int firstTrial = runCount;
    if (!fails(candidates, candidates, target)) return Set.of();

    // ddmin: `delta` always makes the test fail.
    List<UUID> delta = candidates;
    int n = 2;
    while (delta.size() > 1) {
      List<List<UUID>> chunks = splitInto(delta, n);
      List<List<UUID>> subsets = new ArrayList<>(chunks);
      int alone = chunks.size();
      if (n > 2) { // with two chunks, each complement is the other chunk
        for (List<UUID> chunk : chunks) {
          Set<UUID> without = new HashSet<>(chunk);
          subsets.add(delta.stream().filter(id -> !without.contains(id)).toList());
        }
      }

      int found = -1;
      for (int i = 0; i < subsets.size() && found < 0; i++) {
        if (runCount - firstTrial >= limits.maxTrials()) {
          report(
              "WARNING: search stopped after "
                  + limits.maxTrials()
                  + " trials; disabling all "
                  + delta.size()
                  + " invariants left, not a minimal set");
          return new LinkedHashSet<>(delta);
        }
        if (fails(subsets.get(i), candidates, target)) found = i;
      }

      if (found >= 0) {
        delta = subsets.get(found);
        n = found < alone ? 2 : Math.max(n - 1, 2);
      } else if (n >= delta.size()) {
        break;
      } else {
        n = n * 2;
      }
      n = Math.min(n, delta.size());
    }
    return new LinkedHashSet<>(delta);
  }

  /** Runs the suite with only {@code enabled} of the candidates until {@code target} fails. */
  private boolean fails(
      List<UUID> enabled, List<UUID> candidates, TestFailureLogParser.FailureMatch target)
      throws IOException, InterruptedException {
    Set<UUID> off = new HashSet<>(candidates);
    enabled.forEach(off::remove);
    off.addAll(disabled);
    SuiteRun run = runSuite("trial", off, target);
    boolean fails =
        run.result == JavaRunner.RunResult.TEST_FAILURE_KILLED
            || run.failures.containsKey(TestFailureLogParser.key(target));
    say(
        "Trial with "
            + enabled.size()
            + " of "
            + candidates.size()
            + " candidate(s): "
            + (fails ? "test fails" : run.complete() ? "test does not fail" : "did not finish"));
    return fails;
  }

  /**
   * Returns the invariants executed in a run, starting with the last one before {@code test} failed
   * and going back in time, followed by those first executed after it failed.
   */
  private static List<UUID> candidates(SuiteRun run, String test) {
    List<UUID> before = new ArrayList<>();
    List<UUID> after = new ArrayList<>();
    if (run.shmDir != null && Files.isDirectory(run.shmDir.resolve("ex"))) {
      long failed = run.failureTimes.getOrDefault(test, Long.MAX_VALUE);
      for (LogParser.TimedInvariant t : LogParser.readExecutedOrderedFromShm(run.shmDir)) {
        (t.millis() <= failed ? before : after).add(t.id());
      }
    } else {
      before.addAll(LogParser.readExecutedIdsOrdered(run.log));
    }
    Collections.reverse(before);
    before.addAll(after);
    return before;
  }

  // =====================================================================================
  // Running the suite
  // =====================================================================================

  /** One run of the suite. */
  private static final class SuiteRun {
    final Path log;
    final @Nullable Path shmDir;
    final JavaRunner.RunResult result;
    final int exit;
    final Map<String, TestFailureLogParser.FailureMatch> failures;
    final Map<String, Long> failureTimes;

    SuiteRun(
        Path log,
        @Nullable Path shmDir,
        JavaRunner.RunResult result,
        int exit,
        Map<String, TestFailureLogParser.FailureMatch> failures,
        Map<String, Long> failureTimes) {
      this.log = log;
      this.shmDir = shmDir;
      this.result = result;
      this.exit = exit;
      this.failures = failures;
      this.failureTimes = failureTimes;
    }

    boolean complete() {
      return result == JavaRunner.RunResult.NORMAL;
    }
  }

  /**
   * Runs the suite in a fresh copy of the project. A run that hangs is repeated with longer limits,
   * without the invariant that was being evaluated.
   *
   * @param name used in file names
   * @param off invariants that are not evaluated
   * @param target stop as soon as this failure appears; null runs the whole suite
   * @return the first run that finishes, or the last attempt
   */
  private SuiteRun runSuite(
      String name, Set<UUID> off, TestFailureLogParser.@Nullable FailureMatch target)
      throws IOException, InterruptedException {
    String label = name + "-" + ++runCount;
    // Later runs must not overwrite the results of this one; trials have no results to keep.
    Path shmDir = shmRoot.resolve(target == null ? label : "trial");
    resetShmDir(shmDir);
    Path disabledFile = writeDisabledFile(sessionDir, label + "-disabled.txt", off);
    // Without a test name, only the exit status tells whether the run failed.
    TestFailureLogParser.FailureMatch stopAt =
        target != null && target.testId().isPresent() ? target : null;

    for (int attempt = 1; ; attempt++) {
      Path log = sessionDir.resolve(label + (attempt > 1 ? "-attempt" + attempt : "") + ".log");
      Map<String, Long> failureTimes = new ConcurrentHashMap<>();
      Path workDir = freshCopy(projectRoot, "test-filter-" + label);
      JavaRunner.RunResult result;
      try {
        result =
            JavaRunner.runExternalScript(
                script,
                workDir,
                "",
                log,
                timeoutMinutes,
                staleCheckMinutes,
                disabledFile,
                shmDir,
                stopAt,
                m ->
                    failureTimes.putIfAbsent(
                        TestFailureLogParser.key(m), System.currentTimeMillis()));
      } finally {
        deleteTreeQuietly(workDir);
      }
      boolean failed = result != JavaRunner.RunResult.NORMAL || exitedNonZero(log);
      SuiteRun run =
          new SuiteRun(
              log,
              shmDir,
              result,
              failed ? 1 : 0,
              TestFailureLogParser.failedTests(
                  readIfExists(log), result == JavaRunner.RunResult.NORMAL && failed),
              failureTimes);

      boolean stale = result == JavaRunner.RunResult.STALE_KILLED;
      if (!stale && result != JavaRunner.RunResult.HARD_TIMEOUT) return run;
      if (stale) {
        staleCheckMinutes =
            Math.max(staleCheckMinutes, Math.min(staleCheckMinutes * 2, MAX_STALE_CHECK_MINUTES));
      } else {
        timeoutMinutes =
            Math.max(timeoutMinutes, Math.min(timeoutMinutes * 2, limits.maxTimeoutMinutes()));
      }
      Optional<UUID> stuck = LogParser.readCurrentInvariantFromShm(shmDir);
      if (stuck.isPresent()) {
        disabled.add(stuck.get());
        JavaRunner.disableInvariant(disabledFile, stuck.get());
        report("Disabled " + stuck.get() + ", hangs");
      }
      LogParser.clearEvaluationMarkers(shmDir);
      say(label + ": " + result + " in attempt " + attempt + " of " + MAX_ATTEMPTS);
      if (attempt >= MAX_ATTEMPTS) return run;
    }
  }

  private static void say(String message) {
    System.out.println("[DP-TEST-FILTER] " + message);
  }

  private void report(String message) {
    say(message);
    report.add(message);
  }

  /** Splits {@code list} into {@code n} contiguous, roughly-equal, non-empty chunks. */
  private static List<List<UUID>> splitInto(List<UUID> list, int n) {
    List<List<UUID>> chunks = new ArrayList<>();
    int size = list.size();
    int base = size / n;
    int rem = size % n;
    int idx = 0;
    for (int i = 0; i < n && idx < size; i++) {
      int chunkSize = base + (i < rem ? 1 : 0);
      if (chunkSize == 0) continue;
      chunks.add(new ArrayList<>(list.subList(idx, idx + chunkSize)));
      idx += chunkSize;
    }
    return chunks;
  }

  /** Prefix marking a block line commented out by {@link #disableBlocks}. */
  private static final String DISABLED_LINE_PREFIX = "// [DP] test-filter disabled :: ";

  /**
   * Comments out every block in {@code toDisable} within {@code targetMainSrcRoot} — a fresh,
   * pristine clone's source tree, so every line is guaranteed to still hold its original, enabled
   * text before this runs. Unlike the old approach of toggling blocks back and forth in one
   * long-lived working copy, this is one-way (disable only) and never needs to "restore" a block to
   * enabled, since every trial starts from its own untouched clone.
   *
   * @param idx block positions, scanned once from the pristine mainSrcRoot with paths stored
   *     relative to it (see {@link #scanInvariantBlocks}) — resolved here against whichever clone's
   *     {@code targetMainSrcRoot} is passed in
   */
  private static void disableBlocks(BlockIndex idx, Set<UUID> toDisable, Path targetMainSrcRoot)
      throws IOException {

    Map<Path, List<UUID>> byFile = new HashMap<>();
    for (UUID id : toDisable) {
      Block b = idx.blocks.get(id);
      if (b == null) continue;
      byFile.computeIfAbsent(b.file, __ -> new ArrayList<>()).add(id);
    }

    for (Map.Entry<Path, List<UUID>> e : byFile.entrySet()) {
      Path file = targetMainSrcRoot.resolve(e.getKey()).normalize();
      List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);

      for (UUID id : e.getValue()) {
        Block b = idx.blocks.get(id);
        if (b == null) continue;

        for (int lineIdx = b.beginLine; lineIdx <= b.endLine && lineIdx < lines.size(); lineIdx++) {
          lines.set(lineIdx, DISABLED_LINE_PREFIX + lines.get(lineIdx));
        }
      }

      Files.write(file, lines, StandardCharsets.UTF_8);
    }
  }

  // =====================================================================================
  // Shared helpers
  // =====================================================================================

  /**
   * Deletes and recreates {@code ex/}, {@code fail/}, and {@code current/} under {@code shmDir}.
   */
  private static void resetShmDir(Path shmDir) throws IOException {
    for (String sub : new String[] {"ex", "fail", "current"}) {
      Path dir = shmDir.resolve(sub);
      if (Files.isDirectory(dir)) {
        try (var s = Files.list(dir)) {
          for (Path p : (Iterable<Path>) s::iterator) {
            Files.deleteIfExists(p);
          }
        }
      }
      Files.createDirectories(dir);
    }
  }

  /**
   * Writes {@code disabled} (one UUID per line) to {@code sessionDir}/{@code name}, for use as a
   * {@code DP_DISABLED_FILE} — the same runtime skip-list mechanism {@link
   * JavaRunner#disableInvariant} writes for the main pipeline's recovery loop. Each call writes a
   * distinct file (named per trial/attempt) so a run's log/shm can always be correlated back to
   * exactly which set was active for it.
   */
  private static Path writeDisabledFile(Path sessionDir, String name, Set<UUID> disabled)
      throws IOException {
    Path file = sessionDir.resolve(name);
    List<String> lines = new ArrayList<>(disabled.size());
    for (UUID id : disabled) {
      lines.add(id.toString());
    }
    Files.write(file, lines, StandardCharsets.UTF_8);
    return file;
  }

  private static String readIfExists(Path file) throws IOException {
    return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
  }

  /**
   * Marker {@link edu.njit.jerse.oca.JavaRunner} appends to a run log, once, only when the external
   * runner exits with a non-zero code (see {@code JavaRunner.runExternalScript}).
   */
  private static final String NON_ZERO_EXIT_MARKER = "[DP] External runner exited with code";

  private static final int TAIL_CHECK_BYTES = 8192;

  /**
   * Cheaply determines whether a run's process exited non-zero, without reading the whole log file
   * — only the last {@link #TAIL_CHECK_BYTES} bytes are inspected for {@link
   * #NON_ZERO_EXIT_MARKER}, which the runner always appends at the very end of the log when its
   * exit code is non-zero.
   *
   * @param runLog the run's log file
   * @return true if the marker was found in the file's tail (exit was non-zero)
   * @throws IOException if the file cannot be read
   */
  private static boolean exitedNonZero(Path runLog) throws IOException {
    if (!Files.isRegularFile(runLog)) return false;

    long size = Files.size(runLog);
    int tailSize = (int) Math.min(size, TAIL_CHECK_BYTES);
    if (tailSize == 0) return false;

    byte[] buf = new byte[tailSize];
    try (RandomAccessFile raf = new RandomAccessFile(runLog.toFile(), "r")) {
      raf.seek(size - tailSize);
      raf.readFully(buf);
    }

    return new String(buf, StandardCharsets.UTF_8).contains(NON_ZERO_EXIT_MARKER);
  }

  /**
   * Scans source files to locate invariant blocks and associate them with UUIDs.
   *
   * <p>Blocks are identified using begin/end markers and mapped to their source file locations,
   * stored relative to {@code mainSrcRoot} (see {@link Block}) so the resulting index is reusable
   * against any later clone of this same source tree, not just the one scanned here.
   *
   * @param mainSrcRoot root of the source tree
   * @return index mapping invariant IDs to source blocks
   * @throws IOException if file traversal fails
   */
  private static BlockIndex scanInvariantBlocks(Path mainSrcRoot) throws IOException {
    BlockIndex index = new BlockIndex();

    try (var walk = Files.walk(mainSrcRoot)) {
      for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);

        int i = 0;
        while (i < lines.size()) {
          String line = lines.get(i);

          boolean begin = line.contains(ONELINE_BEGIN) || line.contains(BLOCK_BEGIN);

          if (!begin) {
            i++;
            continue;
          }

          int beginLine = i;
          int endLine = -1;

          for (int j = i; j < lines.size(); j++) {
            String s = lines.get(j);
            if (s.contains(ONELINE_END) || s.contains(BLOCK_END)) {
              endLine = j;
              break;
            }
          }

          if (endLine < 0) {
            i++;
            continue;
          }

          StringBuilder blockText = new StringBuilder();
          for (int j = beginLine; j <= endLine; j++) {
            blockText.append(lines.get(j)).append('\n');
          }

          Matcher m = UUID_PATTERN.matcher(blockText.toString());
          while (m.find()) {
            UUID id = UUID.fromString(m.group());
            index.blocks.put(id, new Block(id, mainSrcRoot.relativize(file), beginLine, endLine));
          }

          i = endLine + 1;
        }
      }
    }

    return index;
  }

  /**
   * Reads invariant-to-method mappings from the registry file.
   *
   * @param registryPath path to registry file
   * @return mapping from invariant UUID to method identifier
   * @throws IOException if reading fails
   */
  private static Map<UUID, String> readRegistryMethods(Path registryPath) throws IOException {
    Map<UUID, String> out = new HashMap<>();

    if (!Files.isRegularFile(registryPath)) return out;

    for (String line : Files.readAllLines(registryPath, StandardCharsets.UTF_8)) {
      if (line.isBlank()) continue;

      Optional<String> idStr = extract(line, "\"id\":\"", "\"");
      Optional<String> element = extract(line, "\"element\":\"", "\"");

      if (idStr.isEmpty() || element.isEmpty()) continue;

      try {
        out.put(UUID.fromString(idStr.get()), unescapeJson(element.get()));
      } catch (IllegalArgumentException ignored) {
      }
    }

    return out;
  }

  /**
   * Extracts a substring between two delimiters.
   *
   * @param s source string
   * @param start starting delimiter
   * @param end ending delimiter
   * @return extracted substring if present
   */
  private static Optional<String> extract(String s, String start, String end) {
    int i = s.indexOf(start);
    if (i < 0) return Optional.empty();

    int from = i + start.length();
    int j = s.indexOf(end, from);
    if (j < 0) return Optional.empty();

    return Optional.of(s.substring(from, j));
  }

  /**
   * Performs minimal unescaping of JSON string values.
   *
   * @param s escaped string
   * @return unescaped string
   */
  private static String unescapeJson(String s) {
    return s.replace("\\\"", "\"").replace("\\\\", "\\");
  }

  /**
   * Creates a new working copy from an existing snapshot.
   *
   * @param snapshot source snapshot
   * @param prefix prefix for naming the new copy
   * @return path to new copy
   * @throws IOException if copying fails
   */
  private static Path freshCopy(Path snapshot, String prefix) throws IOException {
    Path parent = snapshot.getParent();
    if (parent == null) {
      parent = Path.of(System.getProperty("java.io.tmpdir"));
    }

    Path dst = parent.resolve(prefix + "-" + System.nanoTime());
    copyTree(snapshot, dst);
    return dst;
  }

  /**
   * Recursively copies a directory tree.
   *
   * <p>Prevents copying into overlapping directories.
   *
   * @param from source directory
   * @param to destination directory
   * @throws IOException if copying fails
   */
  private static void copyTree(Path from, Path to) throws IOException {
    Path src = from.toAbsolutePath().normalize();
    Path dst = to.toAbsolutePath().normalize();

    if (dst.startsWith(src) || src.startsWith(dst)) {
      throw new IllegalStateException("Refusing overlapping copy: " + src + " -> " + dst);
    }

    Files.walkFileTree(
        src,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
              throws IOException {
            Files.createDirectories(dst.resolve(src.relativize(dir)));
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Path target = dst.resolve(src.relativize(file));
            Files.copy(
                file,
                target,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.COPY_ATTRIBUTES);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  /**
   * Directory a project copy's parent should live under — the same parent {@link #freshCopy} uses
   * for project clones, so the lightweight session directory (logs + shm only) sits alongside them
   * rather than under a filesystem with different space/permissions characteristics.
   */
  private static Path sessionParentDir(Path snapshot) {
    Path parent = snapshot.getParent();
    return parent != null ? parent : Path.of(System.getProperty("java.io.tmpdir"));
  }

  /**
   * Picks a tmpfs-backed shm directory for this call's trials, using the exact same selection
   * {@code App}'s own main recovery loop uses for the initial run: {@code DP_SHM_BASE} if set,
   * otherwise {@code /dev/shm} if writable. Falls back to a directory under {@code
   * sessionParentDir} only if neither is available (e.g. a sandbox with no tmpfs), matching App's
   * own log-only-fallback behavior in spirit.
   */
  private static Path resolveShmDir(Path injectedProjectRoot) {
    String shmBase = System.getenv("DP_SHM_BASE");
    if (shmBase != null && !shmBase.isBlank()) {
      return Path.of(shmBase).resolve("daikonpp-test-filter-" + ProcessHandle.current().pid());
    }
    Path devShm = Path.of("/dev/shm");
    if (Files.isDirectory(devShm) && Files.isWritable(devShm)) {
      return devShm.resolve("daikonpp-test-filter-" + ProcessHandle.current().pid());
    }
    return sessionParentDir(injectedProjectRoot)
        .resolve("daikonpp-test-filter-shm-" + ProcessHandle.current().pid());
  }

  /** Recursively deletes a directory tree, logging (not throwing) on failure. */
  private static void deleteTreeQuietly(Path root) {
    try {
      if (!Files.exists(root)) return;
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              Files.deleteIfExists(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                throws IOException {
              Files.deleteIfExists(dir);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException e) {
      System.err.println(
          "[DP-TEST-FILTER] Warning: failed to delete trial copy " + root + ": " + e.getMessage());
    }
  }

  /** Index of invariant blocks keyed by their UUID. */
  private static final class BlockIndex {
    final Map<UUID, Block> blocks = new HashMap<>();
  }

  /**
   * Represents a contiguous invariant block in a source file.
   *
   * <p>{@code file} is stored <em>relative</em> to the mainSrcRoot the index was scanned from — not
   * absolute — so the same {@link BlockIndex}, built once from the pristine source, can be resolved
   * against any fresh clone's own mainSrcRoot (see {@link #disableBlocks}).
   */
  private static final class Block {
    final UUID id;
    final Path file;
    final int beginLine;
    final int endLine;

    Block(UUID id, Path file, int beginLine, int endLine) {
      this.id = id;
      this.file = file;
      this.beginLine = beginLine;
      this.endLine = endLine;
    }
  }

  /** Result of test-based invariant filtering. */
  public static final class Result {
    public final Path finalProjectRoot;
    public final Path finalMainSrcRoot;
    public final Path finalRunLog;
    public final Set<UUID> removedIds;
    public final List<String> report;
    public final int finalExitCode;
    public final @Nullable Path finalShmDir;
    public final boolean incomplete;
    public final List<Path> temporaryDirs;

    /**
     * @param finalProjectRoot copy of the project without the disabled invariants
     * @param finalMainSrcRoot its main source directory
     * @param finalRunLog log of the run that the final results come from
     * @param removedIds invariants that were disabled
     * @param report what was disabled or ignored, and why
     * @param finalExitCode 0 if that run passed
     * @param finalShmDir directory with the results of that run, or null if nothing was disabled
     *     and the results of the initial run stand
     * @param incomplete whether that run was stopped before its end
     * @param temporaryDirs directories the caller may delete
     */
    Result(
        Path finalProjectRoot,
        Path finalMainSrcRoot,
        Path finalRunLog,
        Set<UUID> removedIds,
        List<String> report,
        int finalExitCode,
        @Nullable Path finalShmDir,
        boolean incomplete,
        List<Path> temporaryDirs) {
      this.finalProjectRoot = finalProjectRoot;
      this.finalMainSrcRoot = finalMainSrcRoot;
      this.finalRunLog = finalRunLog;
      this.removedIds = removedIds;
      this.report = report;
      this.finalExitCode = finalExitCode;
      this.finalShmDir = finalShmDir;
      this.incomplete = incomplete;
      this.temporaryDirs = temporaryDirs;
    }
  }
}
