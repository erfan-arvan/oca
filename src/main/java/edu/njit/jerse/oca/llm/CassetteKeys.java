package edu.njit.jerse.oca.llm;

import edu.njit.jerse.oca.config.DpConfig;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Chooses the cassette keys of a prompt.
 *
 * <p>Normally the key also covers the model, its settings, and the repetition number, so that a
 * recorded answer is never replayed for another model or as another repetition. Older cassettes are
 * keyed by the prompt alone; they are read only when asked for, or to estimate the length of
 * answers in an offline dry run.
 *
 * @param identity what the key covers besides the prompt, or null for the prompt alone
 * @param readPromptOnlyKeys whether to also look for a cassette keyed by the prompt alone
 */
record CassetteKeys(@Nullable Map<String, Object> identity, boolean readPromptOnlyKeys) {

  /** Keys by the prompt alone. */
  static final CassetteKeys PROMPT_ONLY = new CassetteKeys(null, false);

  /**
   * Returns the keys to use for a configuration.
   *
   * @param config configuration
   * @return the keys
   */
  static CassetteKeys of(DpConfig config) {
    if (config.cassetteKeyPromptOnly()) return PROMPT_ONLY;
    Map<String, Object> identity = new TreeMap<>(config.llmSettings().asMap());
    String repetition = config.llmRepetition();
    if (repetition != null) identity.put("repetition", repetition);
    return new CassetteKeys(identity, config.disableRealLlm() && config.llmDryRun());
  }

  /** The key under which a new answer is recorded. */
  String toWrite(String system, String user) {
    return Cassette.key(system, user, identity);
  }

  /** The keys under which a recorded answer may be found, best first. */
  List<String> toRead(String system, String user) {
    String key = toWrite(system, user);
    return readPromptOnlyKeys ? List.of(key, Cassette.key(system, user)) : List.of(key);
  }
}
