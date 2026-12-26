package edu.njit.jerse.oca.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.checkerframework.checker.nullness.qual.Nullable;

/** Posts JSON, retrying requests that failed for a reason that may go away. */
final class JsonHttpClient {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final long MAX_BACKOFF_MS = 60_000;

  // HTTP/1.1: some model servers mishandle Java's default attempt to upgrade to HTTP/2.
  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(10))
          .build();

  private final Duration timeout;
  private final int maxRetries;

  /**
   * @param timeout time limit of each attempt
   * @param maxRetries number of further attempts after a temporary failure
   */
  JsonHttpClient(Duration timeout, int maxRetries) {
    this.timeout = timeout;
    this.maxRetries = maxRetries;
  }

  /**
   * Posts a JSON body and returns the JSON response.
   *
   * @param uri destination
   * @param bearerToken value for the Authorization header, or null to send none
   * @param body request body
   * @return response body
   * @throws IOException if the last attempt failed, or an attempt failed permanently
   * @throws InterruptedException if the thread is interrupted
   */
  JsonNode post(URI uri, @Nullable String bearerToken, JsonNode body)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    if (bearerToken != null && !bearerToken.isBlank()) {
      request.header("Authorization", "Bearer " + bearerToken.trim());
    }

    for (int attempt = 0; ; attempt++) {
      IOException failure;
      long waitMs = backoffMs(attempt);
      try {
        HttpResponse<String> response =
            http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status == 200) return parse(response.body());
        String error = "HTTP " + status + ": " + abbreviate(response.body());
        if (status != 408 && status != 429 && status < 500) throw new PermanentFailure(error, null);
        failure = new IOException(error);
        waitMs = Math.max(waitMs, retryAfterMs(response));
      } catch (PermanentFailure e) {
        throw e;
      } catch (IOException e) {
        failure = e; // connection problem or timeout
      }
      if (attempt >= maxRetries) throw failure;
      System.err.printf(
          "[DP-LLM] retry %d of %d in %d s: %s%n",
          attempt + 1, maxRetries, (waitMs + 999) / 1000, failure);
      Thread.sleep(waitMs);
    }
  }

  private static final class PermanentFailure extends IOException {
    PermanentFailure(String message, @Nullable Throwable cause) {
      super(message, cause);
    }
  }

  private static JsonNode parse(String body) throws PermanentFailure {
    try {
      return JSON.readTree(body);
    } catch (JsonProcessingException e) {
      throw new PermanentFailure("response is not JSON: " + abbreviate(body), e);
    }
  }

  /** 1 s, 2 s, 4 s, ... plus up to 50% so that parallel requests do not retry together. */
  private static long backoffMs(int attempt) {
    long base = Math.min(MAX_BACKOFF_MS, 1000L << Math.min(attempt, 6));
    return base + ThreadLocalRandom.current().nextLong(base / 2 + 1);
  }

  private static long retryAfterMs(HttpResponse<?> response) {
    try {
      long seconds = Long.parseLong(response.headers().firstValue("Retry-After").orElse("0"));
      return Math.min(MAX_BACKOFF_MS, Math.max(0, seconds) * 1000);
    } catch (NumberFormatException e) {
      return 0; // an HTTP date
    }
  }

  private static String abbreviate(String text) {
    String line = text.replaceAll("\\s+", " ").trim();
    return line.length() > 200 ? line.substring(0, 200) + "..." : line;
  }
}
