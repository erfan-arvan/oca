package edu.njit.jerse.oca;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.njit.jerse.oca.config.DpConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs must not share a working copy. */
class IsolationTest {

  @TempDir Path tmp;

  @Test
  void runsThatStartTogetherGetTheirOwnCopy() throws Exception {
    Path source = Files.createDirectories(tmp.resolve("source"));
    Files.writeString(source.resolve("A.java"), "class A {}");
    String before = System.getProperty("dp.workDir");
    System.setProperty("dp.workDir", tmp.resolve("work").toString());
    try {
      DpConfig config = DpConfig.fromEnv();
      List<Path> copies =
          IntStream.range(0, 8)
              .parallel()
              .mapToObj(
                  i -> {
                    try {
                      return App.prepareWorkingCopy(source, config);
                    } catch (Exception e) {
                      throw new IllegalStateException(e);
                    }
                  })
              .toList();
      Set<Path> distinct = new HashSet<>(copies);
      assertEquals(8, distinct.size());
      for (Path copy : distinct) assertTrue(Files.exists(copy.resolve("A.java")));
    } finally {
      if (before == null) System.clearProperty("dp.workDir");
      else System.setProperty("dp.workDir", before);
    }
  }
}
