package edu.njit.jerse.oca.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import edu.njit.jerse.oca.config.LlmSettings;
import edu.njit.jerse.oca.config.LlmSettings.Backend;
import edu.njit.jerse.oca.config.LlmSettings.ResponseFormat;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class LocalLlmClientTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ANSWER = "{\"invariants\": [{\"expression\": \"n > 0\"}]}";

  private record Reply(int status, String body) {}

  private final Deque<Reply> replies = new ArrayDeque<>();
  private final List<JsonNode> requests = new ArrayList<>();
  private final List<String> paths = new ArrayList<>();
  private final List<String> authorizations = new ArrayList<>();
  private HttpServer server;
  private String url;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
          paths.add(exchange.getRequestURI().getPath());
          authorizations.add(
              String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
          Reply reply = replies.remove();
          byte[] body = reply.body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(reply.status, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  public void sendsOpenAiCompatibleRequests() throws Exception {
    replies.add(new Reply(200, chat(ANSWER, "stop")));
    String thinkingOff = "{\"chat_template_kwargs\": {\"enable_thinking\": false}}";
    LlmSettings settings =
        new LlmSettings(
            "local",
            Backend.OPENAI,
            "m",
            ResponseFormat.JSON_SCHEMA,
            0.5,
            0.9,
            7L,
            100L,
            null,
            thinkingOff);

    var items = client(settings, url + "/v1/", "secret", 0).complete("sys", "usr");

    assertEquals("n > 0", items.get(0).expression);
    assertEquals(List.of("/v1/chat/completions"), paths);
    assertEquals(List.of("Bearer secret"), authorizations);
    JsonNode request = requests.get(0);
    assertEquals("m", request.path("model").asText());
    assertEquals("sys", request.at("/messages/0/content").asText());
    assertEquals("usr", request.at("/messages/1/content").asText());
    assertEquals(0.5, request.path("temperature").asDouble());
    assertEquals(0.9, request.path("top_p").asDouble());
    assertEquals(7, request.path("seed").asLong());
    assertEquals(100, request.path("max_tokens").asLong());
    assertEquals(
        "array",
        request.at("/response_format/json_schema/schema/properties/invariants/type").asText());
    assertFalse(request.at("/chat_template_kwargs/enable_thinking").asBoolean(true));
  }

  @Test
  public void sendsOllamaRequests() throws Exception {
    replies.add(new Reply(200, JSON.writeValueAsString(Map.of("response", ANSWER))));
    LlmSettings settings =
        new LlmSettings(
            "local",
            Backend.OLLAMA,
            "m",
            ResponseFormat.JSON_SCHEMA,
            0.5,
            null,
            7L,
            100L,
            8192L,
            null);

    client(settings, url, null, 0).complete("sys", "usr");

    assertEquals(List.of("/api/generate"), paths);
    assertEquals(List.of("null"), authorizations);
    JsonNode request = requests.get(0);
    assertEquals("sys\n\nusr", request.path("prompt").asText());
    assertEquals("object", request.at("/format/type").asText());
    assertEquals(
        JSON.readTree("{\"temperature\":0.5,\"seed\":7,\"num_predict\":100,\"num_ctx\":8192}"),
        JSON.readTree(request.path("options").toString()));
  }

  @Test
  public void leavesUnsetValuesToTheServer() throws Exception {
    replies.add(new Reply(200, chat(ANSWER, "stop")));
    client(plain(), url, null, 0).complete("sys", "usr");
    List<String> fields = new ArrayList<>();
    requests.get(0).fieldNames().forEachRemaining(fields::add);
    assertEquals(List.of("model", "messages"), fields);
  }

  @Test
  public void retriesTemporaryFailuresOnly() throws Exception {
    replies.add(new Reply(429, "slow down"));
    replies.add(new Reply(200, chat(ANSWER, "stop")));
    assertEquals(1, client(plain(), url, null, 1).complete("s", "u").size());
    assertEquals(2, requests.size());

    replies.add(new Reply(401, "bad token"));
    IOException e =
        assertThrows(IOException.class, () -> client(plain(), url, null, 3).complete("s", "u"));
    assertEquals(3, requests.size());
    assertTrue(e.getMessage().contains("HTTP 401: bad token"), e.getMessage());
  }

  @Test
  public void truncatedAnswerIsAFailureThatNamesTheReason() throws Exception {
    replies.add(new Reply(200, chat("{\"invariants\": [{\"expr", "length")));
    IOException e =
        assertThrows(IOException.class, () -> client(plain(), url, null, 0).complete("s", "u"));
    assertTrue(e.getMessage().contains("length"), e.getMessage());
  }

  @Test
  public void rejectsInvalidExtraBody() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LlmSettings(
                "local",
                Backend.OPENAI,
                "m",
                ResponseFormat.NONE,
                null,
                null,
                null,
                null,
                null,
                "[1]"));
  }

  private static LlmSettings plain() {
    return new LlmSettings(
        "local", Backend.OPENAI, "m", ResponseFormat.NONE, null, null, null, null, null, null);
  }

  private static LocalLlmClient client(
      LlmSettings settings, String url, String key, int maxRetries) {
    return new LocalLlmClient(settings, url, key, Duration.ofSeconds(10), maxRetries);
  }

  private static String chat(String content, String finishReason) throws IOException {
    return JSON.writeValueAsString(
        Map.of(
            "choices",
            List.of(Map.of("message", Map.of("content", content), "finish_reason", finishReason))));
  }
}
