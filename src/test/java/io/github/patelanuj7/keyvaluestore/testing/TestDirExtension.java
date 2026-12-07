package io.github.patelanuj7.keyvaluestore.testing;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Backs {@link TestDir}. Deletion is retried for a few seconds, because on Windows a file that a
 * test has closed can stay "delete pending" while another process (Defender, the search indexer)
 * still has it open, which makes its directory look non-empty. If deletion still fails on Windows,
 * the directory is left behind with a warning rather than failing a test that passed. Elsewhere a
 * deletion failure is an error, since it would point to a leaked file handle.
 */
public final class TestDirExtension implements BeforeEachCallback, AfterEachCallback {

  private static final boolean WINDOWS =
      System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
  private static final ExtensionContext.Namespace NS =
      ExtensionContext.Namespace.create(TestDirExtension.class);

  @Override
  public void beforeEach(ExtensionContext context) throws Exception {
    Object instance = context.getRequiredTestInstance();
    List<Path> created = new ArrayList<>();
    for (Class<?> c = instance.getClass(); c != null; c = c.getSuperclass()) {
      for (Field field : c.getDeclaredFields()) {
        if (field.isAnnotationPresent(TestDir.class)) {
          if (field.getType() != Path.class) {
            throw new IllegalStateException("@TestDir field must be a Path: " + field);
          }
          Path dir = Files.createTempDirectory("kvtest-");
          field.setAccessible(true);
          field.set(instance, dir);
          created.add(dir);
        }
      }
    }
    context.getStore(NS).put("dirs", created);
  }

  @Override
  public void afterEach(ExtensionContext context) throws Exception {
    @SuppressWarnings("unchecked")
    List<Path> dirs = (List<Path>) context.getStore(NS).get("dirs", List.class);
    if (dirs != null) {
      for (Path dir : dirs) {
        deleteRecursively(dir);
      }
    }
  }

  /** Deletes {@code dir} and everything in it, retrying on Windows. */
  public static void deleteRecursively(Path dir) throws IOException, InterruptedException {
    IOException last = null;
    int attempts = WINDOWS ? 50 : 1;
    for (int i = 0; i < attempts; i++) {
      try {
        tryDelete(dir);
        return;
      } catch (IOException e) {
        last = e;
        Thread.sleep(50);
      }
    }
    if (WINDOWS) {
      System.err.println("warning: could not delete test directory " + dir + ": " + last);
      return;
    }
    throw last;
  }

  private static void tryDelete(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(dir)) {
      paths = walk.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path p : paths) {
      Files.deleteIfExists(p);
    }
  }
}
