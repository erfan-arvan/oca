package edu.njit.jerse.oca.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.njit.jerse.oca.llm.LlmInvariantGenerator.InvariantsOut;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Reads the invariants from a model's text answer.
 *
 * <p>Models that are not forced to follow a schema often wrap the JSON in a code fence, surround it
 * with prose or reasoning, or add fields. Those answers are accepted. An answer without a complete
 * JSON value is an error, never an empty list.
 */
final class InvariantResponseParser {

  private static final ObjectMapper JSON =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private static final String END_OF_REASONING = "</think>";

  private InvariantResponseParser() {}

  /**
   * Parses a model's answer.
   *
   * @param answer the text returned by the model
   * @return the proposed invariants, possibly none
   * @throws IOException if the answer does not contain a list of invariants
   */
  static List<InvariantsOut.Item> parse(@Nullable String answer) throws IOException {
    if (answer == null || answer.isBlank()) throw new IOException("empty answer");

    String text = answer;
    int reasoningEnd = text.lastIndexOf(END_OF_REASONING);
    if (reasoningEnd >= 0) text = text.substring(reasoningEnd + END_OF_REASONING.length());

    for (String candidate : jsonCandidates(text)) {
      JsonNode root;
      try {
        root = JSON.readTree(candidate);
      } catch (JsonProcessingException e) {
        continue;
      }
      JsonNode invariants = root.isObject() ? root.get("invariants") : root;
      if (invariants == null || !invariants.isArray()) continue;
      List<InvariantsOut.Item> items = items(invariants);
      // e.g. the "[0]" in prose about "a[0]"
      if (!items.isEmpty() && items.stream().allMatch(i -> i.expression.isBlank())) continue;
      return items;
    }
    throw new IOException("answer is not a JSON list of invariants");
  }

  /** Substrings that may be the JSON value, most likely first. */
  private static Set<String> jsonCandidates(String text) {
    Set<String> candidates = new LinkedHashSet<>();
    candidates.add(text.trim());
    int name = text.indexOf("\"invariants\"");
    if (name >= 0) addSpan(candidates, text, text.lastIndexOf('{', name), '}');
    addSpan(candidates, text, text.indexOf('['), ']');
    return candidates;
  }

  private static void addSpan(Set<String> candidates, String text, int start, char close) {
    int end = text.lastIndexOf(close);
    if (start >= 0 && end > start) candidates.add(text.substring(start, end + 1));
  }

  private static List<InvariantsOut.Item> items(JsonNode invariants) {
    List<InvariantsOut.Item> items = new ArrayList<>();
    for (JsonNode node : invariants) {
      InvariantsOut.Item item = new InvariantsOut.Item();
      if (node.isTextual()) {
        item.expression = node.asText();
      } else {
        item.expression = node.path("expression").asText("");
        item.rationale = node.path("rationale").asText("");
        item.meta = meta(node.path("meta"));
      }
      items.add(item);
    }
    return items;
  }

  private static List<InvariantsOut.KV> meta(JsonNode node) {
    List<InvariantsOut.KV> meta = new ArrayList<>();
    if (!node.isArray()) return meta;
    for (JsonNode entry : node) {
      InvariantsOut.KV kv = new InvariantsOut.KV();
      kv.key = entry.path("key").asText("");
      kv.value = entry.path("value").asText("");
      meta.add(kv);
    }
    return meta;
  }
}
