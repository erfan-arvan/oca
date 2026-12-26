package edu.njit.jerse.oca.llm;

import java.io.PrintStream;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Counts answered and failed LLM requests, so that failures are not mistaken for empty answers. */
public final class LlmRequestStats {

  private static final int MAX_REASONS_SHOWN = 5;

  private final AtomicInteger answered = new AtomicInteger();
  private final AtomicInteger failed = new AtomicInteger();
  private final ConcurrentHashMap<String, AtomicInteger> reasons = new ConcurrentHashMap<>();

  /** Records a request whose response could be used, even if it proposes no invariants. */
  public void recordAnswer() {
    answered.incrementAndGet();
  }

  /**
   * Records a request that produced no usable response.
   *
   * @param failure the reason
   */
  public void recordFailure(Throwable failure) {
    failed.incrementAndGet();
    String reason = describe(failure);
    reasons.computeIfAbsent(reason, __ -> new AtomicInteger()).incrementAndGet();
  }

  /** Number of requests with a usable response. */
  public int answered() {
    return answered.get();
  }

  /** Number of requests without a usable response. */
  public int failed() {
    return failed.get();
  }

  /**
   * Prints the counts and the most frequent failure reasons.
   *
   * @param out destination
   * @param points number of program points for which a request was planned
   */
  public void print(PrintStream out, int points) {
    int ok = answered.get();
    int bad = failed.get();
    out.println(
        ">>> LLM requests: points="
            + points
            + " answered="
            + ok
            + " failed="
            + bad
            + " unfinished="
            + Math.max(0, points - ok - bad));
    reasons.entrySet().stream()
        .sorted(
            Comparator.comparingInt((Map.Entry<String, AtomicInteger> e) -> e.getValue().get())
                .reversed())
        .limit(MAX_REASONS_SHOWN)
        .forEach(e -> out.println("    failed " + e.getValue() + "x: " + e.getKey()));
  }

  private static String describe(Throwable failure) {
    StringBuilder sb = new StringBuilder(oneLine(failure));
    Throwable cause = failure.getCause();
    if (cause != null) sb.append(" (").append(oneLine(cause)).append(')');
    return sb.toString();
  }

  private static String oneLine(Throwable t) {
    String text = t.getMessage() == null ? t.toString() : t.getMessage();
    text = String.valueOf(text).replaceAll("\\s+", " ").trim();
    return text.length() > 300 ? text.substring(0, 300) + "..." : text;
  }
}
