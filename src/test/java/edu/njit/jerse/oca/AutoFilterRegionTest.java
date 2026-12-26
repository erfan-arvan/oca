package edu.njit.jerse.oca;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The auto-filter must disable only the guard that contains a compile error. */
class AutoFilterRegionTest {

  private static final List<String> LINES =
      List.of(
          "class A {", // 1
          "  // __DP_INVARIANT_BEGIN__", // 2
          "  guard1();", // 3
          "  // __DP_INVARIANT_END__", // 4
          "  projectCode();", // 5
          "  // __DP_INVARIANT_BEGIN__", // 6
          "  guard2();", // 7
          "  // __DP_INVARIANT_END__", // 8
          "}"); // 9

  @TempDir Path dir;

  private Path write() throws Exception {
    return Files.write(dir.resolve("A.java"), LINES);
  }

  @Test
  void errorInsideAGuardDisablesOnlyThatGuard() throws Exception {
    for (int line = 6; line <= 8; line++) {
      Path file = write();
      assertEquals(1, JavaRunner.removeInvariantRegion(file, line));
      List<String> after = Files.readAllLines(file);
      assertEquals(LINES.subList(0, 5), after.subList(0, 5));
      for (int i = 5; i < 8; i++) assertTrue(after.get(i).startsWith("// [DP] disabled"));
      assertEquals("}", after.get(8));
    }
  }

  @Test
  void errorOutsideTheGuardsChangesNothing() throws Exception {
    for (int line : new int[] {1, 5, 9}) {
      Path file = write();
      assertEquals(0, JavaRunner.removeInvariantRegion(file, line));
      assertEquals(LINES, Files.readAllLines(file));
    }
  }

  @Test
  void errorBetweenGuardsKeepsTheProjectCodeAndTheOtherGuards() throws Exception {
    // The first guard does not compile and also causes an error in the project code after it.
    String injected =
        "class B {\n  static int f() {\n"
            + "    // __DP_INVARIANT_BEGIN__\n    int x = missing();\n    // __DP_INVARIANT_END__\n"
            + "    int x = 1;\n"
            + "    // __DP_INVARIANT_BEGIN__\n    ;\n    // __DP_INVARIANT_END__\n"
            + "    return x;\n  }\n}\n";
    Path work = Files.createDirectories(dir.resolve("work"));
    Path src = Files.createDirectories(dir.resolve("src"));
    Path file = Files.writeString(work.resolve("B.java"), injected);
    Files.writeString(
        src.resolve("B.java"), "class B {\n  static int f() {\n    return 1;\n  }\n}\n");

    JavaRunner.compileWithAutoFilter(work, src, dir.resolve("classes"), "", 10, 20);

    List<String> before = injected.lines().toList();
    List<String> after = Files.readAllLines(file);
    for (int i = 0; i < before.size(); i++) {
      boolean firstGuard = i >= 2 && i <= 4;
      assertEquals(firstGuard, after.get(i).startsWith("// [DP] disabled"));
      if (!firstGuard) assertEquals(before.get(i), after.get(i));
    }
  }
}
