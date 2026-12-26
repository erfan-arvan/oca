package edu.njit.jerse.oca;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ShmDirTest {

  @TempDir Path tmp;

  @Test
  public void usesWorkDirWhenDevShmIsMissing() throws IOException {
    Path dir = App.createShmDir(null, tmp.resolve("missing"), tmp.resolve("work"));
    assertTrue(Files.isDirectory(dir));
    assertTrue(dir.startsWith(tmp.resolve("work").toAbsolutePath()));
  }

  @Test
  public void prefersConfiguredBaseThenDevShm() throws IOException {
    Path devShm = Files.createDirectories(tmp.resolve("devshm"));
    assertTrue(App.createShmDir(null, devShm, tmp).startsWith(devShm.toAbsolutePath()));
    Path base = tmp.resolve("base");
    assertTrue(App.createShmDir(base.toString(), devShm, tmp).startsWith(base.toAbsolutePath()));
  }

  @Test
  public void failsWhenConfiguredBaseCannotBeCreated() throws IOException {
    Path file = Files.writeString(tmp.resolve("file"), "x");
    assertThrows(IOException.class, () -> App.createShmDir(file.toString(), tmp, tmp));
  }
}
