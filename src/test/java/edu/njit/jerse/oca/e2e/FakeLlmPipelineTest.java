package edu.njit.jerse.oca.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import edu.njit.jerse.oca.App;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the whole pipeline on a tiny project, with a local HTTP server in place of the LLM. */
public class FakeLlmPipelineTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final Map<String, String> savedProperties = new HashMap<>();
  private HttpServer server;
  private Path project;
  private volatile List<String> candidates = List.of();
  private volatile int status = 200;
  private final AtomicInteger requests = new AtomicInteger();

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/api/generate",
        exchange -> {
          requests.incrementAndGet();
          String prompt =
              JSON.readTree(exchange.getRequestBody().readAllBytes()).get("prompt").asText();
          // Propose candidates only at the entry of check(int).
          boolean target = prompt.contains("void check(int") && !prompt.contains("METHOD_EXIT");
          byte[] body =
              JSON.writeValueAsBytes(
                  Map.of("response", answer(target ? candidates : List.<String>of())));
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();

    set("dp.llmProvider", "local");
    set("dp.llmLocalModel", "fake");
    set("dp.llmLocalUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    set("dp.llmMaxRetries", "0");
    set("dp.disableRealLlm", "false");
    set("dp.llmCassettes", tmp.resolve("cassettes").toString());
    set("dp.contexts", "METHOD_BODY,SCOPE");
    set("dp.noQualityFilter", "true");
    set("dp.workDir", tmp.resolve("work").toString());
    set("dp.registry", tmp.resolve("registry.jsonl").toString());
    set("dp.outcomes", tmp.resolve("outcomes.jsonl").toString());

    project = Files.createDirectories(tmp.resolve("project"));
    Path pkg = Files.createDirectories(project.resolve("src/sample"));
    Files.writeString(
        pkg.resolve("Checker.java"),
        """
        package sample;
        public class Checker {
          static int calls = 0;
          static boolean bump(int n) { calls++; return true; }
          static void check(int n) { }
          public static void main(String[] args) {
            for (String a : args) check(Integer.parseInt(a));
            if (calls != 0) throw new AssertionError("calls = " + calls);
          }
        }
        """);
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
    savedProperties.forEach(
        (key, value) -> {
          if (value == null) System.clearProperty(key);
          else System.setProperty(key, value);
        });
  }

  @Test
  public void falsificationInALaterJvmIsReported() throws Exception {
    candidates = List.of("n < 3", "n > 0");
    assertEquals(
        Map.of("n < 3", "FALSIFIED", "n > 0", "HELD"),
        runPipeline("java -cp out sample.Checker 1", "java -cp out sample.Checker 5"));
  }

  @Test
  public void outcomesReflectTheTestFilter() throws Exception {
    set("dp.testFilter", "true");
    candidates = List.of("bump(n)", "n < 3", "n > 0");
    assertEquals(
        Map.of("bump(n)", "DISABLED", "n < 3", "FALSIFIED", "n > 0", "HELD"),
        runPipeline("java -cp out sample.Checker 1 5"));
    assertTrue(Files.exists(tmp.resolve("daikonpp_outcomes_before_test_filter.jsonl")));
  }

  @Test
  public void runFailsWhenEveryLlmRequestFails() {
    status = 500;
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> runPipeline("java -cp out sample.Checker 1"));
    assertTrue(e.getMessage().contains("All LLM requests failed"));
  }

  @Test
  public void recordingsAreReplayedOnlyForTheSameModelSettingsAndRepetition() throws Exception {
    String test = "java -cp out sample.Checker 1";
    candidates = List.of("n > 0");
    runPipeline(test);
    int perRun = requests.get();
    assertTrue(perRun > 0);

    candidates = List.of("n != 7");
    assertEquals(Map.of("n > 0", "HELD"), runPipeline(test));
    assertEquals(perRun, requests.get(), "same configuration: replayed");

    int expected = perRun;
    for (String[] change :
        new String[][] {
          {"dp.llmLocalModel", "other"}, {"dp.llmSeed", "2"}, {"dp.llmRepetition", "2"}
        }) {
      set(change[0], change[1]);
      assertEquals(Map.of("n != 7", "HELD"), runPipeline(test), change[0]);
      expected += perRun;
      assertEquals(expected, requests.get(), change[0]);
    }
  }

  // ---- helpers ----

  /** Runs Oca and returns the verdict of each candidate expression. */
  private Map<String, String> runPipeline(String... testCommands) throws Exception {
    List<String> script = new ArrayList<>(List.of("set -e", "mkdir -p out"));
    script.add("javac -d out $(find src -name '*.java')");
    script.addAll(List.of(testCommands));
    Files.write(project.resolve("run.sh"), script);

    App.main(
        new String[] {
          "--external-project",
          "--project-root",
          project.toString(),
          "--main-src",
          "src",
          "--runner-script",
          "run.sh",
          "5"
        });

    Map<String, String> expressions = new HashMap<>();
    for (JsonNode r : readJsonl("registry.jsonl")) {
      expressions.put(r.get("id").asText(), r.get("expr").asText());
    }
    Map<String, String> verdicts = new TreeMap<>();
    for (JsonNode o : readJsonl("outcomes.jsonl")) {
      verdicts.put(expressions.get(o.get("id").asText()), o.get("verdict").asText());
    }
    return verdicts;
  }

  private List<JsonNode> readJsonl(String name) throws IOException {
    List<JsonNode> rows = new ArrayList<>();
    for (String line : Files.readAllLines(tmp.resolve(name), StandardCharsets.UTF_8)) {
      if (!line.isBlank()) rows.add(JSON.readTree(line));
    }
    return rows;
  }

  private static String answer(List<String> expressions) throws IOException {
    List<Map<String, String>> items = new ArrayList<>();
    for (String e : expressions) items.add(Map.of("expression", e));
    return JSON.writeValueAsString(Map.of("invariants", items));
  }

  private void set(String key, String value) {
    if (!savedProperties.containsKey(key)) savedProperties.put(key, System.getProperty(key));
    System.setProperty(key, value);
  }
}
