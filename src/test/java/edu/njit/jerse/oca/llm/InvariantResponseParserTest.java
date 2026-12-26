package edu.njit.jerse.oca.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

public class InvariantResponseParserTest {

  private static final String PLAIN = "{\"invariants\": [{\"expression\": \"n > 0\"}]}";

  @Test
  public void acceptsPlainJson() throws IOException {
    assertEquals(List.of("n > 0"), expressions(PLAIN));
    assertEquals(List.of(), expressions("{\"invariants\": []}"));
  }

  @Test
  public void acceptsCodeFencesProseAndReasoning() throws IOException {
    assertEquals(List.of("n > 0"), expressions("```json\n" + PLAIN + "\n```"));
    assertEquals(List.of("n > 0"), expressions("For a set {n}:\n" + PLAIN + "\nDone."));
    assertEquals(
        List.of("n > 0"), expressions("<think>maybe {\"invariants\": [\"x\"]}?</think>\n" + PLAIN));
  }

  @Test
  public void acceptsExtraFieldsAndBareLists() throws IOException {
    assertEquals(
        List.of("n > 0"),
        expressions(
            "{\"note\": 1, \"invariants\": [{\"expression\": \"n > 0\", \"confidence\": 0.9}]}"));
    assertEquals(List.of("a[0] > 0", "b"), expressions("[\"a[0] > 0\", {\"expression\": \"b\"}]"));
    assertEquals(List.of("n > 0"), expressions("```\n[\"n > 0\"]\n```"));
  }

  @Test
  public void keepsRationaleAndMeta() throws IOException {
    var item =
        InvariantResponseParser.parse(
                "{\"invariants\": [{\"expression\": \"n > 0\", \"rationale\": \"why\","
                    + " \"meta\": [{\"key\": \"k\", \"value\": \"v\"}]}]}")
            .get(0);
    assertEquals("why", item.rationale);
    assertEquals("k", item.meta.get(0).key);
    assertEquals("v", item.meta.get(0).value);
  }

  @Test
  public void rejectsAnswersWithoutACompleteList() {
    String truncated = "{\"invariants\": [{\"expression\": \"n > 0\"}, {\"expression\": \"n <";
    for (String bad :
        new String[] {null, "", "No invariants.", "a[0] is set", "{\"a\": 1}", truncated}) {
      assertThrows(IOException.class, () -> InvariantResponseParser.parse(bad), bad);
    }
  }

  private static List<String> expressions(String answer) throws IOException {
    return InvariantResponseParser.parse(answer).stream()
        .map(i -> i.expression)
        .collect(Collectors.toList());
  }
}
