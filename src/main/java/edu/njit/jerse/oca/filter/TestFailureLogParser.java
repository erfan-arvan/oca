package edu.njit.jerse.oca.filter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Detects test-failure signatures in the text of an external test runner's log, across several
 * common test-tool output formats.
 *
 * <p>This is a line-by-line, pattern-based scan — it does not rely on the runner process's exit
 * code, since a non-zero exit code alone does not say whether a real test assertion failed versus
 * some unrelated build/tooling problem. Each recognized line is reported as a {@link FailureMatch},
 * tagged with the name of the format that matched it.
 *
 * <p>Recognized formats include (with representative example lines):
 *
 * <ul>
 *   <li>Maven Surefire/Failsafe per-test line — {@code [ERROR] pkg.TestClass.method -- Time
 *       elapsed: 0.01 s <<< FAILURE!}
 *   <li>Maven Surefire/Failsafe inline error — {@code [ERROR] Run 1: TestClass.testMethod:157
 *       expected: <100> but was: <99>}
 *   <li>Maven Surefire/Failsafe arrow-style error — {@code [ERROR] TestClass.testMethod:42 »
 *       NullPointer ...}
 *   <li>Gradle/Checkstyle test-event line — {@code SomeClass > someMethod FAILED}
 *   <li>Gradle/JUnit build summary — {@code X tests completed, Y failed}
 *   <li>JUnit5 console-launcher summary — {@code [ 1 tests failed ]}
 *   <li>JUnit5 console-launcher failures header — {@code Failures (1):}
 *   <li>TestNG per-test failure — {@code FAILED: someMethod}
 *   <li>Surefire/JUnit/TestNG numeric summary — {@code Tests run: 5, Failures: 1, Errors: 0,
 *       Skipped: 0}
 *   <li>Generic assertion/comparison exceptions — lines mentioning {@code AssertionError}, {@code
 *       AssertionFailedError}, or {@code ComparisonFailure}
 * </ul>
 *
 * <p>New formats can be added by appending to {@link #FORMATS} — nothing else needs to change.
 */
public final class TestFailureLogParser {

  private TestFailureLogParser() {}

  /**
   * One recognized test-failure output format: a name plus the pattern that identifies it, and an
   * optional pattern whose first capturing group extracts a stable "which test is this" identity
   * string from a matched line (null if the format doesn't carry one on a single line).
   *
   * <p>The identity string lets callers confirm that a failure seen on a later run is the
   * <em>same</em> failure as one seen previously (e.g. during delta-debugging trial reruns), rather
   * than a coincidental, unrelated failure elsewhere in the suite.
   */
  public record FailureFormat(String name, Pattern pattern, @Nullable Pattern testIdPattern) {}

  /** A single matched failure line, with the format that recognized it. */
  public record FailureMatch(String format, int lineNumber, String line, Optional<String> testId) {}

  /** The class named at the end of "Tests run: ... <<< FAILURE! -- in pkg.TestClass". */
  private static final Pattern SUREFIRE_CLASS =
      Pattern.compile("<<< (?:FAILURE|ERROR)!\\s+-+\\s+in\\s+(\\S+)");

  /**
   * The formats that name the failing test, most precise first. Build tools report one failure in
   * several of them, so only the most precise ones of a run are used.
   */
  private static final List<Set<String>> PRECISION =
      List.of(
          Set.of("maven-surefire-test", "gradle-test-event", "testng-failed"),
          Set.of("maven-surefire-inline", "maven-surefire-arrow"),
          Set.of("surefire-summary-failures", "surefire-summary-errors"));

  private static final List<FailureFormat> FORMATS =
      List.of(
          // Maven Surefire/Failsafe per-test line, in versions 3 and 2:
          //   "[ERROR] pkg.TestClass.method -- Time elapsed: 0.01 s <<< FAILURE!"
          //   "[ERROR] method(pkg.TestClass)  Time elapsed: 0.01 s  <<< ERROR!"
          new FailureFormat(
              "maven-surefire-test",
              Pattern.compile(
                  "^\\[ERROR]\\s+(?!Tests run:)\\S.*Time elapsed:.*<<< (?:FAILURE|ERROR)!"),
              Pattern.compile("^\\[ERROR]\\s+(\\S.*?)\\s+(?:--\\s+)?Time elapsed:")),

          // Maven Surefire/Failsafe arrow style: "TestClass.testMethod:42 » SomeException ..."
          // (checked before the more general inline pattern below, since it's a strict subset)
          new FailureFormat(
              "maven-surefire-arrow",
              Pattern.compile("^\\[ERROR]\\s+[\\w.$]+\\.\\w+:\\d+\\s*».*$"),
              Pattern.compile("([\\w.$]+\\.\\w+):\\d+")),

          // Maven Surefire/Failsafe: "[ERROR]   Run 1: TestClass.testMethod:157 expected: ..."
          new FailureFormat(
              "maven-surefire-inline",
              Pattern.compile("^\\[ERROR]\\s+(?:Run\\s+\\d+:\\s+)?[\\w.$]+\\.\\w+:\\d+\\s+.*$"),
              Pattern.compile("([\\w.$]+\\.\\w+):\\d+")),

          // Gradle (and Checkstyle-via-Gradle) test-event line: "Class > method FAILED"
          new FailureFormat(
              "gradle-test-event",
              Pattern.compile("^\\S+(?:\\.\\S+)*\\s*>\\s*\\S+.*\\bFAILED\\s*$"),
              Pattern.compile("^(.*\\S)\\s+FAILED\\s*$")),

          // JUnit5 console-launcher run summary: "[    1 tests failed      ]"
          new FailureFormat(
              "junit5-summary",
              Pattern.compile(
                  "^\\[\\s*[1-9]\\d*\\s+tests?\\s+failed\\s*]\\s*$", Pattern.CASE_INSENSITIVE),
              null),

          // JUnit5 console-launcher failures section header: "Failures (1):"
          new FailureFormat(
              "junit5-failures-header",
              Pattern.compile("^Failures\\s*\\([1-9]\\d*\\)\\s*:?\\s*$"),
              null),

          // TestNG per-test failure line: "FAILED: someMethod"
          new FailureFormat(
              "testng-failed",
              Pattern.compile("^FAILED:\\s+\\S+.*$"),
              Pattern.compile("^FAILED:\\s+(\\S+)")),

          // Surefire/JUnit4/TestNG numeric summary with at least one failure or error.
          new FailureFormat(
              "surefire-summary-failures",
              Pattern.compile("Tests run:\\s*\\d+,\\s*Failures:\\s*[1-9]\\d*"),
              SUREFIRE_CLASS),
          new FailureFormat(
              "surefire-summary-errors",
              Pattern.compile("Tests run:\\s*\\d+,\\s*Failures:\\s*\\d+,\\s*Errors:\\s*[1-9]\\d*"),
              SUREFIRE_CLASS),

          // Generic assertion/comparison exception mentions (JUnit3/4/5, Hamcrest, etc.)
          new FailureFormat(
              "assertion-exception",
              Pattern.compile(
                  ".*\\b(AssertionError|AssertionFailedError|ComparisonFailure|opentest4j\\.\\w+)\\b.*"),
              null));

  /**
   * Scans every line of {@code logText} and returns every line that matches a known test-failure
   * format, in the order they appear.
   *
   * @param logText full text of a test-runner log
   * @return all recognized failure matches, earliest first
   */
  public static List<FailureMatch> findFailures(String logText) {
    List<FailureMatch> out = new ArrayList<>();
    if (logText == null || logText.isEmpty()) return out;

    String[] lines = logText.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      matchLine(lines[i], i + 1).ifPresent(out::add);
    }
    return out;
  }

  /**
   * Matches a single line against every known format, for real-time (as-it-streams) detection —
   * e.g. from a process's stdout reader, one line at a time — without needing to accumulate or
   * re-scan a whole log file.
   *
   * @param line one line of output (a trailing {@code \r}, if any, is stripped)
   * @param lineNumber the line's 1-based position, recorded on the returned match for context
   * @return the first matching format, if any
   */
  public static Optional<FailureMatch> matchLine(String line, int lineNumber) {
    String stripped = stripTrailingCr(line);
    for (FailureFormat fmt : FORMATS) {
      if (fmt.pattern().matcher(stripped).find()) {
        return Optional.of(
            new FailureMatch(fmt.name(), lineNumber, stripped, extractTestId(fmt, stripped)));
      }
    }
    return Optional.empty();
  }

  /**
   * Decides whether two matches represent the <em>same</em> underlying test failure, as opposed to
   * two different (possibly unrelated) failures that both happen to match a known format.
   *
   * <p>Requires the same format; if both matches carry an extracted {@link FailureMatch#testId()},
   * that must also match. Formats with no reliable per-line test identity (e.g. numeric summary
   * lines) fall back to comparing the format alone.
   *
   * @param a one match
   * @param b another match
   * @return true if {@code b} should be treated as a recurrence of {@code a}
   */
  public static boolean isSameFailure(FailureMatch a, FailureMatch b) {
    if (!a.format().equals(b.format())) return false;
    if (a.testId().isPresent() && b.testId().isPresent()) {
      return a.testId().get().equals(b.testId().get());
    }
    return true;
  }

  /**
   * Identifies the test that failed, or only the kind of failure if the line does not name a test.
   *
   * @param match a recognized failure line
   * @return a key that is the same whenever the same test fails
   */
  public static String key(FailureMatch match) {
    // Object identities in the names of parameterized tests differ between runs.
    return match
        .testId()
        .map(id -> id.replaceAll("@[0-9a-f]+", "@"))
        .orElse("<" + match.format() + ">");
  }

  /**
   * Returns the tests that failed in a run.
   *
   * <p>A failure whose line does not name a test counts only if the run failed and no failing test
   * was named: for example, a passing test may log an {@code AssertionError}.
   *
   * @param logText full text of a test-runner log
   * @param exitedNonZero whether the runner reported a failure
   * @return the first line of each failed test, by {@link #key}, in the order of the log
   */
  public static Map<String, FailureMatch> failedTests(String logText, boolean exitedNonZero) {
    List<FailureMatch> all = findFailures(logText);
    for (Set<String> formats : PRECISION) {
      Map<String, FailureMatch> named = new LinkedHashMap<>();
      for (FailureMatch m : all) {
        if (m.testId().isPresent() && formats.contains(m.format())) named.putIfAbsent(key(m), m);
      }
      if (!named.isEmpty()) return named;
    }
    Map<String, FailureMatch> unnamed = new LinkedHashMap<>();
    if (exitedNonZero && !all.isEmpty()) unnamed.put(key(all.get(0)), all.get(0));
    return unnamed;
  }

  private static Optional<String> extractTestId(FailureFormat fmt, String line) {
    Pattern testIdPattern = fmt.testIdPattern();
    if (testIdPattern == null) return Optional.empty();
    Matcher m = testIdPattern.matcher(line);
    return m.find() ? Optional.ofNullable(m.group(1)) : Optional.empty();
  }

  /**
   * Returns the first recognized test-failure line in {@code logText}, if any.
   *
   * @param logText full text of a test-runner log
   * @return the earliest failure match, or empty if no known format was found
   */
  public static Optional<FailureMatch> firstFailure(String logText) {
    List<FailureMatch> all = findFailures(logText);
    return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
  }

  /**
   * Convenience check for whether {@code logText} contains any recognized test-failure signature.
   *
   * @param logText full text of a test-runner log
   * @return true if at least one known failure format matched
   */
  public static boolean hasFailure(String logText) {
    return firstFailure(logText).isPresent();
  }

  private static String stripTrailingCr(String line) {
    return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
  }
}
