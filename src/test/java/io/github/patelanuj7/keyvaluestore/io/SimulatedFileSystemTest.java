package io.github.patelanuj7.keyvaluestore.io;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;

class SimulatedFileSystemTest {

  private static final Path DIR = Path.of("sim", "data").toAbsolutePath();
  private static final Path A = DIR.resolve("a");
  private static final Path B = DIR.resolve("b");

  private final SimulatedFileSystem fs = new SimulatedFileSystem(1, false);

  private FileIO freshProcess() throws IOException {
    FileIO io = fs.process();
    io.createDirectories(DIR);
    return io;
  }

  private static void write(FileIO io, Path file, String text, boolean force) throws IOException {
    try (FileChannel ch =
        io.open(
            file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      ch.write(ByteBuffer.wrap(text.getBytes(UTF_8)));
      if (force) {
        ch.force(false);
      }
    }
  }

  private static String read(FileIO io, Path file) throws IOException {
    try (FileChannel ch = io.open(file, StandardOpenOption.READ)) {
      ByteBuffer buf = ByteBuffer.allocate((int) ch.size());
      ch.read(buf, 0);
      return new String(buf.array(), UTF_8);
    }
  }

  @Test
  void unsyncedBytesAreLostAndSyncedBytesSurvive() throws IOException {
    FileIO io = freshProcess();
    write(io, A, "durable", true);
    io.fsyncDirectory(DIR);
    write(io, A, "+volatile", false);
    assertThat(read(io, A)).isEqualTo("durable+volatile");

    fs.crash();
    assertThat(read(fs.process(), A)).isEqualTo("durable");
  }

  @Test
  void aNewFileNeedsADirectoryFsyncToSurvive() throws IOException {
    FileIO io = freshProcess();
    write(io, A, "data", true); // contents forced, directory entry not
    fs.crash();
    assertThat(fs.process().list(DIR)).isEmpty();

    io = fs.process();
    write(io, A, "data", true);
    io.fsyncDirectory(DIR);
    fs.crash();
    assertThat(fs.process().list(DIR)).containsExactly(A);
  }

  @Test
  void renamesAndDeletesRevertWithoutADirectoryFsync() throws IOException {
    FileIO io = freshProcess();
    write(io, A, "data", true);
    io.fsyncDirectory(DIR);
    io.atomicMove(A, B);
    fs.crash();
    io = fs.process();
    assertThat(io.list(DIR)).containsExactly(A);

    io.delete(A);
    fs.crash();
    io = fs.process();
    assertThat(read(io, A)).isEqualTo("data");

    io.atomicMove(A, B);
    io.fsyncDirectory(DIR);
    fs.crash();
    assertThat(fs.process().list(DIR)).containsExactly(B);
  }

  @Test
  void tornWritesKeepAPrefixOfTheUnsyncedTail() throws IOException {
    SimulatedFileSystem torn = new SimulatedFileSystem(7, true);
    boolean sawPartial = false;
    for (int i = 0; i < 50 && !sawPartial; i++) {
      FileIO io = torn.process();
      io.createDirectories(DIR);
      Path file = DIR.resolve("f" + i);
      write(io, file, "base", true);
      io.fsyncDirectory(DIR);
      write(io, file, "0123456789", false);
      torn.crash();
      String after = read(torn.process(), file);
      assertThat("base0123456789").startsWith(after);
      assertThat(after).startsWith("base");
      sawPartial |= after.length() > 4 && after.length() < 14;
    }
    assertThat(sawPartial).isTrue();
  }

  @Test
  void theOldProcessIsDeadAfterACrash() throws IOException {
    FileIO io = freshProcess();
    FileChannel ch = io.open(A, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    fs.crash();
    assertThatThrownBy(() -> ch.write(ByteBuffer.allocate(1))).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> io.list(DIR)).isInstanceOf(IOException.class);
    // The directory lock dies with the process.
    fs.process().lockDirectory(DIR);
  }

  @Test
  void crashAtMutationStopsTheNthMutatingCall() throws IOException {
    FileIO io = freshProcess();
    write(io, A, "x", true);
    io.fsyncDirectory(DIR);
    fs.crashAtMutation(2);
    try (FileChannel ch = io.open(A, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      ch.write(ByteBuffer.wrap("y".getBytes(UTF_8))); // mutation 1
      assertThatThrownBy(() -> ch.force(false)) // mutation 2
          .hasMessageContaining("simulated power loss");
    }
    assertThat(fs.crashes()).isEqualTo(1);
    assertThat(read(fs.process(), A)).isEqualTo("x");
  }

  @Test
  void missingFilesAreReportedLikeTheRealFileSystem() throws IOException {
    FileIO io = freshProcess();
    assertThatThrownBy(() -> io.open(A, StandardOpenOption.READ))
        .isInstanceOf(NoSuchFileException.class);
    assertThatThrownBy(() -> io.delete(A)).isInstanceOf(NoSuchFileException.class);
    assertThatThrownBy(() -> io.list(DIR.resolve("nope"))).isInstanceOf(NoSuchFileException.class);
  }
}
