package edu.njit.jerse.oca.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class CassetteKeysTest {

  private static final Map<String, Object> MODEL = Map.of("model", "m");

  @TempDir Path dir;

  @Test
  public void keyCoversTheIdentity() {
    String key = new CassetteKeys(MODEL, false).toWrite("s", "u");
    assertEquals(key, new CassetteKeys(Map.of("model", "m"), true).toWrite("s", "u"));
    assertNotEquals(key, new CassetteKeys(Map.of("model", "n"), false).toWrite("s", "u"));
    assertNotEquals(key, Cassette.key("s", "u"));
    assertEquals(Cassette.key("s", "u"), CassetteKeys.PROMPT_ONLY.toWrite("s", "u"));
  }

  @Test
  public void readsPromptOnlyCassettesOnlyWhenAllowed() throws IOException {
    Files.writeString(
        dir.resolve(Cassette.key("s", "u") + ".json"),
        "{\"invariants\": [{\"expression\": \"n > 0\"}]}");

    var allowed = new ReplayingLlmClient(dir, new CassetteKeys(MODEL, true));
    assertEquals("n > 0", allowed.complete("s", "u").get(0).expression);

    var strict = new ReplayingLlmClient(dir, new CassetteKeys(MODEL, false));
    assertThrows(IOException.class, () -> strict.complete("s", "u"));
  }
}
