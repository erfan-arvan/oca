package edu.njit.jerse.oca.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.njit.jerse.oca.config.DpConfig;
import edu.njit.jerse.oca.config.LlmSettings;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * {@link LlmClient} for servers other than the OpenAI API: Ollama ({@code /api/generate}), or any
 * server with an OpenAI-compatible {@code /chat/completions} endpoint, such as vLLM and NRP.
 *
 * <p>Asks for the same response format as {@link RealOpenAILlmClient}, unless configured otherwise.
 * {@link InvariantResponseParser} tolerates common deviations from it.
 */
public final class LocalLlmClient implements LlmClient {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The structure of {@link LlmInvariantGenerator.InvariantsOut}. */
  private static final String SCHEMA =
      """
      {"type": "object", "additionalProperties": false, "required": ["invariants"], "properties": {
        "invariants": {"type": "array", "items": {
          "type": "object", "additionalProperties": false,
          "required": ["expression", "rationale", "meta"],
          "properties": {
            "expression": {"type": "string",
              "description": "A pure Java boolean expression valid at the point."},
            "rationale": {"type": "string",
              "description": "Optional rationale for why this invariant might hold."},
            "meta": {"type": "array", "description": "Optional metadata as key/value pairs.",
              "items": {"type": "object", "additionalProperties": false,
                "required": ["key", "value"],
                "properties": {"key": {"type": "string"}, "value": {"type": "string"}}}}}}}}}
      """;

  private final LlmSettings settings;
  private final String baseUrl;
  private final @Nullable String apiKey;
  private final JsonHttpClient http;

  public LocalLlmClient(DpConfig config) {
    this(
        config.llmSettings(),
        config.llmLocalUrl(),
        config.llmLocalApiKey(),
        Duration.ofSeconds(config.llmPerReqTimeoutSec()),
        config.llmMaxRetries());
  }

  /**
   * @param settings model, protocol, and sampling settings
   * @param baseUrl server address; for the OpenAI protocol it includes the version, e.g. {@code
   *     https://host/v1}
   * @param apiKey bearer token, or null if the server needs none
   * @param timeout time limit of each attempt
   * @param maxRetries number of further attempts after a temporary failure
   */
  public LocalLlmClient(
      LlmSettings settings,
      String baseUrl,
      @Nullable String apiKey,
      Duration timeout,
      int maxRetries) {
    this.settings = settings;
    this.baseUrl = baseUrl.replaceAll("/+$", "");
    this.apiKey = apiKey;
    this.http = new JsonHttpClient(timeout, maxRetries);
  }

  /**
   * Sends a prompt to the server and returns the proposed invariants.
   *
   * @param system system prompt
   * @param user user prompt
   * @return invariants parsed from the model's answer
   * @throws IOException if the request fails or the answer cannot be parsed
   */
  @Override
  public List<LlmInvariantGenerator.InvariantsOut.Item> complete(String system, String user)
      throws IOException {
    boolean ollama = settings.backend() == LlmSettings.Backend.OLLAMA;
    ObjectNode request = ollama ? ollamaRequest(system, user) : chatRequest(system, user);
    String extraBody = settings.extraBody();
    if (extraBody != null) request.setAll((ObjectNode) JSON.readTree(extraBody));

    JsonNode response;
    try {
      URI uri = URI.create(baseUrl + (ollama ? "/api/generate" : "/chat/completions"));
      response = http.post(uri, apiKey, request);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("LLM request interrupted", e);
    }

    JsonNode choice = response.path("choices").path(0);
    JsonNode answer = ollama ? response.path("response") : choice.path("message").path("content");
    String endReason =
        (ollama ? response.path("done_reason") : choice.path("finish_reason")).asText("unknown");
    try {
      return InvariantResponseParser.parse(answer.isTextual() ? answer.asText() : null);
    } catch (IOException e) {
      throw new IOException(
          "Unusable LLM answer: " + e.getMessage() + " (finish reason: " + endReason + ")");
    }
  }

  private ObjectNode ollamaRequest(String system, String user) throws JsonProcessingException {
    ObjectNode request = JSON.createObjectNode();
    request.put("model", settings.model());
    request.put("prompt", system + "\n\n" + user);
    request.put("stream", false);
    switch (settings.responseFormat()) {
      case JSON_SCHEMA -> request.set("format", JSON.readTree(SCHEMA));
      case JSON_OBJECT -> request.put("format", "json");
      case NONE -> {}
    }
    ObjectNode options = JSON.createObjectNode();
    putSampling(options);
    putIfSet(options, "num_predict", settings.maxTokens());
    putIfSet(options, "num_ctx", settings.numCtx());
    if (!options.isEmpty()) request.set("options", options);
    return request;
  }

  private ObjectNode chatRequest(String system, String user) throws JsonProcessingException {
    ObjectNode request = JSON.createObjectNode();
    request.put("model", settings.model());
    request
        .putArray("messages")
        .add(JSON.createObjectNode().put("role", "system").put("content", system))
        .add(JSON.createObjectNode().put("role", "user").put("content", user));
    switch (settings.responseFormat()) {
      case JSON_SCHEMA -> {
        ObjectNode schema = JSON.createObjectNode().put("name", "invariants").put("strict", true);
        schema.set("schema", JSON.readTree(SCHEMA));
        request.putObject("response_format").put("type", "json_schema").set("json_schema", schema);
      }
      case JSON_OBJECT -> request.putObject("response_format").put("type", "json_object");
      case NONE -> {}
    }
    putSampling(request);
    putIfSet(request, "max_tokens", settings.maxTokens());
    return request;
  }

  private void putSampling(ObjectNode target) {
    putIfSet(target, "temperature", settings.temperature());
    putIfSet(target, "top_p", settings.topP());
    putIfSet(target, "seed", settings.seed());
  }

  private static void putIfSet(ObjectNode target, String field, @Nullable Number value) {
    if (value != null) target.set(field, JSON.<JsonNode>valueToTree(value));
  }
}
