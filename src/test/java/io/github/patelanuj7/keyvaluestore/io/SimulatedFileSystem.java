package io.github.patelanuj7.keyvaluestore.io;

import io.github.patelanuj7.keyvaluestore.store.StorageException;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * An in-memory file system that tracks what a power loss would keep, for testing durability without
 * pulling the plug.
 *
 * <p>Every file has two versions of its contents: what the running process sees, and what is
 * <em>durable</em>, updated only by {@link FileChannel#force}. Directories likewise have a live and
 * a durable set of entries; creating, renaming and deleting a file change only the live one, until
 * {@link FileIO#fsyncDirectory} on the parent copies it to the durable one. This is the strict
 * POSIX contract. Real file systems are often kinder (ext4 usually persists a rename before the
 * data that follows it), which is exactly why {@code kill -9} tests cannot catch a missing
 * directory fsync and this can.
 *
 * <p>{@link #crash()} models a power loss: every file reverts to its durable contents, every
 * directory to its durable entries, and the old "process" (the {@link FileIO} from {@link
 * #process()}) fails on every later call. With torn writes enabled, a file that was being appended
 * to keeps its durable contents plus a random prefix of the unsynced tail, as when some but not all
 * dirty pages reached the disk. {@link #crashAtMutation} triggers the crash at the N-th mutating
 * operation, so a test can crash the engine at every point of a multi-step operation.
 *
 * <p>Simplifications: directories themselves are durable as soon as they are created; unsynced data
 * is lost or kept as a prefix, never reordered within a file; and file metadata other than the size
 * is not modelled.
 */
public final class SimulatedFileSystem {

  private final SplittableRandom random;
  private final boolean tornWrites;
  private final Map<Path, Inode> live = new HashMap<>();
  private final Map<Path, Inode> durable = new HashMap<>();
  private final Set<Path> directories = new HashSet<>();
  private final Set<Path> locked = new HashSet<>();
  private int generation;
  private long mutations;
  private long crashAtMutation = -1;
  private int crashes;

  /**
   * @param seed seed for the torn-write prefix lengths
   * @param tornWrites whether a crash keeps a random prefix of unsynced appended data
   */
  public SimulatedFileSystem(long seed, boolean tornWrites) {
    this.random = new SplittableRandom(seed);
    this.tornWrites = tornWrites;
  }

  /** A file's bytes as the process sees them, and as of its last {@code force}. */
  private static final class Inode {
    byte[] data = new byte[0];
    int size;
    byte[] durableData = new byte[0];
  }

  /**
   * A {@link FileIO} for a new "process". It stops working (every call throws) after the next
   * {@link #crash()}, like the files of a process that lost power.
   */
  public synchronized FileIO process() {
    return new Process(generation);
  }

  /** Simulates a power loss now. */
  public synchronized void crash() {
    generation++;
    crashes++;
    crashAtMutation = -1;
    locked.clear();
    Set<Inode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Inode inode : durable.values()) {
      if (seen.add(inode)) {
        byte[] kept = inode.durableData;
        int extra = inode.size - kept.length;
        if (tornWrites
            && extra > 0
            && Arrays.equals(inode.data, 0, kept.length, kept, 0, kept.length)) {
          kept = Arrays.copyOf(inode.data, kept.length + random.nextInt(extra + 1));
        }
        inode.data = kept.clone();
        inode.size = kept.length;
        inode.durableData = kept.clone();
      }
    }
    live.clear();
    live.putAll(durable);
  }

  /**
   * Arranges for the {@code n}-th mutating operation from now (1 = the next one) to crash the file
   * system instead of running: writes, forces, truncations, file creations, deletes, renames and
   * directory fsyncs count.
   */
  public synchronized void crashAtMutation(long n) {
    if (n < 1) {
      throw new IllegalArgumentException("n must be >= 1");
    }
    crashAtMutation = mutations + n;
  }

  /** Mutating operations performed so far. */
  public synchronized long mutations() {
    return mutations;
  }

  /** Crashes so far. */
  public synchronized int crashes() {
    return crashes;
  }

  private static Path key(Path path) {
    return path.toAbsolutePath().normalize();
  }

  /** Called before every mutating operation, holding the lock. */
  private void mutate(int gen) throws IOException {
    checkAlive(gen);
    mutations++;
    if (mutations == crashAtMutation) {
      crash();
      throw new IOException("simulated power loss");
    }
  }

  private void checkAlive(int gen) throws IOException {
    if (gen != generation) {
      throw new IOException("simulated process is dead: the file system crashed");
    }
  }

  private void checkDirectory(Path dir) throws NoSuchFileException {
    if (!directories.contains(dir)) {
      throw new NoSuchFileException(dir.toString());
    }
  }

  /** The {@link FileIO} of one simulated process lifetime. */
  private final class Process implements FileIO {
    private final int gen;

    Process(int gen) {
      this.gen = gen;
    }

    @Override
    public FileChannel open(Path file, OpenOption... options) throws IOException {
      Set<OpenOption> opts = Set.of(options);
      Path k = key(file);
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        checkDirectory(k.getParent());
        Inode inode = live.get(k);
        if (inode != null && opts.contains(StandardOpenOption.CREATE_NEW)) {
          throw new FileAlreadyExistsException(k.toString());
        }
        boolean write =
            opts.contains(StandardOpenOption.WRITE) || opts.contains(StandardOpenOption.APPEND);
        if (inode == null) {
          if (!write
              || !(opts.contains(StandardOpenOption.CREATE)
                  || opts.contains(StandardOpenOption.CREATE_NEW))) {
            throw new NoSuchFileException(k.toString());
          }
          mutate(gen);
          inode = new Inode();
          live.put(k, inode);
        } else if (write && opts.contains(StandardOpenOption.TRUNCATE_EXISTING)) {
          mutate(gen);
          inode.size = 0;
        }
        boolean read = opts.contains(StandardOpenOption.READ) || !write;
        return new Channel(inode, gen, read, write, opts.contains(StandardOpenOption.APPEND));
      }
    }

    @Override
    public List<Path> list(Path dir) throws IOException {
      Path k = key(dir);
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        checkDirectory(k);
        List<Path> out = new ArrayList<>();
        for (Path p : live.keySet()) {
          if (k.equals(p.getParent())) {
            out.add(p);
          }
        }
        return out;
      }
    }

    @Override
    public long size(Path file) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        Inode inode = live.get(key(file));
        if (inode == null) {
          throw new NoSuchFileException(file.toString());
        }
        return inode.size;
      }
    }

    @Override
    public boolean isDirectory(Path dir) {
      synchronized (SimulatedFileSystem.this) {
        return directories.contains(key(dir));
      }
    }

    @Override
    public void createDirectories(Path dir) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        for (Path p = key(dir); p != null; p = p.getParent()) {
          directories.add(p);
        }
      }
    }

    @Override
    public void delete(Path file) throws IOException {
      Path k = key(file);
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        if (!live.containsKey(k)) {
          throw new NoSuchFileException(k.toString());
        }
        mutate(gen);
        live.remove(k);
      }
    }

    @Override
    public void atomicMove(Path source, Path target) throws IOException {
      Path from = key(source);
      Path to = key(target);
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        if (!live.containsKey(from)) {
          throw new NoSuchFileException(from.toString());
        }
        checkDirectory(to.getParent());
        mutate(gen);
        live.put(to, live.remove(from));
      }
    }

    @Override
    public void fsyncDirectory(Path dir) throws IOException {
      Path k = key(dir);
      synchronized (SimulatedFileSystem.this) {
        checkAlive(gen);
        checkDirectory(k);
        mutate(gen);
        durable.keySet().removeIf(p -> k.equals(p.getParent()) && !live.containsKey(p));
        for (Map.Entry<Path, Inode> e : live.entrySet()) {
          if (k.equals(e.getKey().getParent())) {
            durable.put(e.getKey(), e.getValue());
          }
        }
      }
    }

    @Override
    public Closeable lockDirectory(Path dir) {
      Path k = key(dir);
      synchronized (SimulatedFileSystem.this) {
        if (gen != generation) {
          throw new StorageException("simulated process is dead", null);
        }
        if (!locked.add(k)) {
          throw new StorageException("data directory is already open: " + k, null);
        }
      }
      return () -> {
        synchronized (SimulatedFileSystem.this) {
          if (gen == generation) {
            locked.remove(k);
          }
        }
      };
    }
  }

  /** A channel on a simulated file. Positional and relative reads and writes only. */
  private final class Channel extends FileChannel {
    private final Inode inode;
    private final int gen;
    private final boolean readable;
    private final boolean writable;
    private final boolean append;
    private long position;

    Channel(Inode inode, int gen, boolean readable, boolean writable, boolean append) {
      this.inode = inode;
      this.gen = gen;
      this.readable = readable;
      this.writable = writable;
      this.append = append;
    }

    private void check() throws IOException {
      if (!isOpen()) {
        throw new ClosedChannelException();
      }
      checkAlive(gen);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        int n = read(dst, position);
        if (n > 0) {
          position += n;
        }
        return n;
      }
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
      long total = 0;
      for (int i = offset; i < offset + length; i++) {
        int n = read(dsts[i]);
        if (n < 0) {
          return total == 0 ? -1 : total;
        }
        total += n;
      }
      return total;
    }

    @Override
    public int read(ByteBuffer dst, long at) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        if (!readable) {
          throw new NonReadableChannelException();
        }
        if (at >= inode.size) {
          return -1;
        }
        int n = (int) Math.min(dst.remaining(), inode.size - at);
        dst.put(inode.data, (int) at, n);
        return n;
      }
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        if (append) {
          position = inode.size;
        }
        int n = write(src, position);
        position += n;
        return n;
      }
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      long total = 0;
      for (int i = offset; i < offset + length; i++) {
        total += write(srcs[i]);
      }
      return total;
    }

    @Override
    public int write(ByteBuffer src, long at) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        if (!writable) {
          throw new NonWritableChannelException();
        }
        mutate(gen);
        int n = src.remaining();
        long end = at + n;
        if (end > Integer.MAX_VALUE) {
          throw new IOException("simulated file too large");
        }
        if (end > inode.data.length) {
          inode.data = Arrays.copyOf(inode.data, (int) Math.max(end, 2L * inode.data.length));
        }
        if (at > inode.size) {
          Arrays.fill(inode.data, inode.size, (int) at, (byte) 0);
        }
        src.get(inode.data, (int) at, n);
        inode.size = (int) Math.max(inode.size, end);
        return n;
      }
    }

    @Override
    public long position() throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        return position;
      }
    }

    @Override
    public FileChannel position(long newPosition) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        position = newPosition;
        return this;
      }
    }

    @Override
    public long size() throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        return inode.size;
      }
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        if (!writable) {
          throw new NonWritableChannelException();
        }
        if (size < inode.size) {
          mutate(gen);
          inode.size = (int) size;
        }
        position = Math.min(position, size);
        return this;
      }
    }

    @Override
    public void force(boolean metaData) throws IOException {
      synchronized (SimulatedFileSystem.this) {
        check();
        mutate(gen);
        inode.durableData = Arrays.copyOf(inode.data, inode.size);
      }
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count) {
      throw new UnsupportedOperationException();
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected void implCloseChannel() {}
  }
}
