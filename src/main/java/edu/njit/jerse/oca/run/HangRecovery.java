package edu.njit.jerse.oca.run;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Decides what to do after a run was killed for hanging or for exceeding its time budget.
 *
 * <p>If an invariant was being evaluated, it is disabled. Otherwise the run may just be slow, so it
 * is repeated with a longer limit. Once the limit has reached its cap, the {@link Fallback}
 * applies.
 */
public final class HangRecovery {

  /** What to do when a run at the cap is killed while no invariant is being evaluated. */
  public enum Fallback {
    /** Disable the most recently evaluated invariant and rerun. */
    LAST,
    /** Disable every invariant evaluated before the stall and rerun. */
    ALL,
    /** Stop, and report the results collected so far. */
    STOP;

    /**
     * Parses a configuration value.
     *
     * @param value {@code last}, {@code all}, or {@code stop}, in any case
     * @return the fallback
     */
    public static Fallback parse(String value) {
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "Invalid DP_HANG_FALLBACK: '" + value + "' (expected last, all, or stop)", e);
      }
    }
  }

  /**
   * The next step after a killed run.
   *
   * @param stop whether to give up and report the results collected so far
   * @param disable invariants to disable before rerunning
   * @param reason explanation for the log
   */
  public record Decision(boolean stop, Set<UUID> disable, String reason) {}

  private final Fallback fallback;
  private final int maxFallbackReruns;
  private int fallbackReruns = 0;

  /**
   * @param fallback what to do at the cap when no invariant is being evaluated
   * @param maxFallbackReruns how many times the fallback may rerun before giving up
   */
  public HangRecovery(Fallback fallback, int maxFallbackReruns) {
    this.fallback = fallback;
    this.maxFallbackReruns = maxFallbackReruns;
  }

  /**
   * Decides the next step after a killed run.
   *
   * @param stuck invariant being evaluated when the run was killed, if any
   * @param atCap whether the limit that was exceeded cannot be raised further
   * @param lastEvaluated most recently evaluated invariant of the killed run, if any
   * @param evaluated all invariants evaluated so far
   * @param disabled invariants already disabled
   * @return the decision
   */
  public Decision next(
      Optional<UUID> stuck,
      boolean atCap,
      Optional<UUID> lastEvaluated,
      Set<UUID> evaluated,
      Set<UUID> disabled) {

    if (stuck.isPresent()) {
      return new Decision(
          false, Set.of(stuck.get()), "invariant " + stuck.get() + " was being evaluated");
    }
    if (!atCap) {
      return new Decision(
          false, Set.of(), "no invariant was being evaluated; rerunning with a longer limit");
    }
    if (fallback == Fallback.STOP) {
      return new Decision(
          true, Set.of(), "no invariant was being evaluated and the limit is at its cap");
    }
    if (fallbackReruns >= maxFallbackReruns) {
      return new Decision(true, Set.of(), "still stalling after " + fallbackReruns + " reruns");
    }

    Set<UUID> culprits = new LinkedHashSet<>();
    if (fallback == Fallback.ALL) {
      culprits.addAll(evaluated);
    } else {
      lastEvaluated.ifPresent(culprits::add);
    }
    culprits.removeAll(disabled);
    if (culprits.isEmpty()) {
      return new Decision(
          true, Set.of(), "the run stalls although no enabled invariant was evaluated before it");
    }

    fallbackReruns++;
    return new Decision(
        false,
        culprits,
        "no invariant was being evaluated at the cap; disabling "
            + (fallback == Fallback.ALL
                ? "all " + culprits.size() + " invariants evaluated so far"
                : "the most recently evaluated invariant"));
  }
}
