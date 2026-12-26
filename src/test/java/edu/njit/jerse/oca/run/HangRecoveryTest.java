package edu.njit.jerse.oca.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.njit.jerse.oca.run.HangRecovery.Decision;
import edu.njit.jerse.oca.run.HangRecovery.Fallback;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class HangRecoveryTest {

  private static final UUID A = UUID.randomUUID();
  private static final UUID B = UUID.randomUUID();

  @Test
  public void disablesTheInvariantBeingEvaluated() {
    Decision d =
        new HangRecovery(Fallback.STOP, 0)
            .next(Optional.of(A), true, Optional.of(B), Set.of(A, B), Set.of());
    assertFalse(d.stop());
    assertEquals(Set.of(A), d.disable());
  }

  @Test
  public void onlyRaisesTheLimitBelowTheCap() {
    Decision d =
        new HangRecovery(Fallback.LAST, 5)
            .next(Optional.empty(), false, Optional.of(B), Set.of(A, B), Set.of());
    assertFalse(d.stop());
    assertEquals(Set.of(), d.disable());
  }

  @Test
  public void appliesTheFallbackAtTheCap() {
    assertEquals(Set.of(B), atCap(new HangRecovery(Fallback.LAST, 5), Set.of()).disable());
    assertEquals(Set.of(A, B), atCap(new HangRecovery(Fallback.ALL, 5), Set.of()).disable());
    assertEquals(Set.of(A), atCap(new HangRecovery(Fallback.ALL, 5), Set.of(B)).disable());
    assertTrue(atCap(new HangRecovery(Fallback.STOP, 5), Set.of()).stop());
  }

  @Test
  public void stopsWhenThereIsNothingLeftToDisable() {
    assertTrue(atCap(new HangRecovery(Fallback.LAST, 5), Set.of(B)).stop());
    assertTrue(atCap(new HangRecovery(Fallback.ALL, 5), Set.of(A, B)).stop());
  }

  @Test
  public void stopsAfterTheMaximumNumberOfReruns() {
    HangRecovery recovery = new HangRecovery(Fallback.LAST, 2);
    assertFalse(atCap(recovery, Set.of()).stop());
    assertFalse(atCap(recovery, Set.of()).stop());
    assertTrue(atCap(recovery, Set.of()).stop());
  }

  @Test
  public void parsesFallbackNames() {
    assertEquals(Fallback.LAST, Fallback.parse("last"));
    assertEquals(Fallback.ALL, Fallback.parse(" ALL "));
    assertThrows(IllegalArgumentException.class, () -> Fallback.parse("never"));
  }

  private static Decision atCap(HangRecovery recovery, Set<UUID> disabled) {
    return recovery.next(Optional.empty(), true, Optional.of(B), Set.of(A, B), disabled);
  }
}
