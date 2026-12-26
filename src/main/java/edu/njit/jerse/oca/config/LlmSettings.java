package edu.njit.jerse.oca.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Everything besides the prompt that determines a model's answer. A null value is not sent, so the
 * server's default applies.
 *
 * @param provider {@code openai} (the OpenAI API) or {@code local} (any other server)
 * @param backend protocol of a {@code local} server
 * @param model model name, as the server knows it
 * @param responseFormat how a {@code local} server is asked to constrain the answer
 * @param temperature sampling temperature
 * @param topP nucleus-sampling threshold
 * @param seed sampling seed
 * @param maxTokens maximum number of generated tokens
 * @param numCtx context window in tokens (Ollama only)
 * @param extraBody JSON object with further request fields for a {@code local} server
 */
public record LlmSettings(
    String provider,
    Backend backend,
    String model,
    ResponseFormat responseFormat,
    @Nullable Double temperature,
    @Nullable Double topP,
    @Nullable Long seed,
    @Nullable Long maxTokens,
    @Nullable Long numCtx,
    @Nullable String extraBody) {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** Protocol spoken by a local server. */
  public enum Backend {
    /** Ollama's {@code /api/generate}. */
    OLLAMA,
    /** OpenAI-compatible {@code /chat/completions}, as served by vLLM and NRP. */
    OPENAI;

    static Backend parse(String value) {
      switch (value.trim().toLowerCase(Locale.ROOT)) {
        case "ollama":
          return OLLAMA;
        case "openai":
        case "vllm":
          return OPENAI;
        default:
          throw new IllegalArgumentException(
              "Invalid DP_LLM_LOCAL_BACKEND: '" + value + "' (expected ollama, openai, or vllm)");
      }
    }
  }

  /** How the server is asked to constrain the answer. */
  public enum ResponseFormat {
    /** The answer must match the schema of the invariants list. */
    JSON_SCHEMA,
    /** The answer must be JSON. */
    JSON_OBJECT,
    /** No constraint besides the prompt. */
    NONE;

    static ResponseFormat parse(String value) {
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "Invalid DP_LLM_RESPONSE_FORMAT: '"
                + value
                + "' (expected json_schema, json_object, or none)",
            e);
      }
    }
  }

  /** Checks that {@code extraBody} is a JSON object and normalizes its formatting. */
  public LlmSettings {
    if (extraBody != null) {
      try {
        JsonNode node = JSON.readTree(extraBody);
        if (!node.isObject()) throw new IllegalArgumentException("not a JSON object");
        extraBody = JSON.writeValueAsString(node);
      } catch (JsonProcessingException | IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "Invalid DP_LLM_EXTRA_BODY (expected a JSON object): " + e.getMessage(), e);
      }
    }
  }

  /** The settings that apply to the provider and are not left to the server, in a fixed order. */
  public Map<String, Object> asMap() {
    Map<String, Object> map = new TreeMap<>();
    map.put("provider", provider);
    map.put("model", model);
    putIfSet(map, "temperature", temperature);
    putIfSet(map, "topP", topP);
    putIfSet(map, "seed", seed);
    putIfSet(map, "maxTokens", maxTokens);
    if (provider.equals("local")) {
      map.put("backend", backend.name().toLowerCase(Locale.ROOT));
      map.put("responseFormat", responseFormat.name().toLowerCase(Locale.ROOT));
      if (backend == Backend.OLLAMA) putIfSet(map, "numCtx", numCtx);
      putIfSet(map, "extraBody", extraBody);
    }
    return map;
  }

  private static void putIfSet(Map<String, Object> map, String key, @Nullable Object value) {
    if (value != null) map.put(key, value);
  }
}
