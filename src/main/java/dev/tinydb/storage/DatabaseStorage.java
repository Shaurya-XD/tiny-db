package dev.tinydb.storage;

import dev.tinydb.common.Config;
import dev.tinydb.common.DatabaseBusyException;
import dev.tinydb.common.StorageException;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import dev.tinydb.wal.WriteAheadLog;
import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/** Owns the database and WAL handles for a single-threaded storage session. */
public final class DatabaseStorage implements Closeable {

  private static final Set<Path> OPEN_DATABASES = new HashSet<>();

  private final Path path;
  private final FileIO database;
  private final FileIO logFile;
  private final WriteAheadLog wal;
  private final BufferPool pool;

  private volatile boolean closed;
  private volatile boolean checkpointFailed;

  private DatabaseStorage(
      Path path, FileIO database, FileIO logFile, WriteAheadLog wal, BufferPool pool) {
    this.path = path;
    this.database = database;
    this.logFile = logFile;
    this.wal = wal;
    this.pool = pool;
  }

  /** Acquires the database lock, replays committed WAL pages, and opens the pager. */
  public static DatabaseStorage open(Path databasePath, Config config) throws IOException {
    Objects.requireNonNull(config, "config");
    Path absolute = databasePath.toAbsolutePath().normalize();
    Path parent = absolute.getParent();
    if (parent == null) {
      throw new IllegalArgumentException("Database path must name a file");
    }

    Path path = parent.toRealPath().resolve(absolute.getFileName());
    if (Files.exists(path)) {
      path = path.toRealPath();
    }

    Path fileName = path.getFileName();
    if (fileName == null) {
      throw new IllegalArgumentException("Database path must resolve to a file");
    }
    Path logPath = path.resolveSibling(fileName + ".wal");
    reserve(path);

    FileChannelIO database = null;
    FileChannelIO logFile = null;

    try {
      database = FileChannelIO.open(path);
      database.lockExclusive();

      if (Files.exists(logPath) && Files.isSameFile(path, logPath)) {
        throw new StorageException("The database and WAL must be separate files");
      }
      logFile = FileChannelIO.open(logPath);
      syncParentOnLinux(path);

      WriteAheadLog wal = WriteAheadLog.open(logFile);
      // Replay through the raw file so it can repair pages before the pager reads them.
      wal.checkpoint(database);

      boolean initialize = database.size() == 0;
      Pager pager = Pager.open(database);
      if (initialize) {
        pager.sync();
      }

      BufferPool pool = BufferPool.create(pager, wal, config.bufferPoolPages());
      return new DatabaseStorage(path, database, logFile, wal, pool);
    } catch (IOException | RuntimeException e) {
      closeAfterFailure(logFile, e);
      closeAfterFailure(database, e);
      release(path);
      throw e;
    }
  }

  /** Pins an existing data page for reading or replacement. */
  public PageRef pin(long pageNumber) {
    checkUsable();
    return pool.pin(pageNumber);
  }

  /** Commits pending page replacements to the WAL. */
  public void commit() {
    checkUsable();
    pool.commit();
  }

  /** Drops pending page replacements. */
  public void rollback() {
    checkUsable();
    pool.rollback();
  }

  /** Copies committed pages to the database and resets the WAL. */
  public void checkpoint() {
    checkUsable();
    pool.assertCheckpointReady();

    try {
      wal.checkpoint(database);
    } catch (StorageException e) {
      checkpointFailed = true;
      throw e;
    }
  }

  /** Releases both files and the database lock. Close all page pins first. */
  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    pool.assertNoPins();
    closed = true;

    try {
      try {
        logFile.close();
      } catch (IOException e) {
        closeAfterFailure(database, e);
        throw e;
      }
      database.close();
    } finally {
      release(path);
    }
  }

  private void checkUsable() {
    if (closed) {
      throw new IllegalStateException("Database storage is closed");
    }
    if (checkpointFailed) {
      throw new StorageException("Close and reopen the database after a failed checkpoint");
    }
  }

  private static void reserve(Path path) throws IOException {
    synchronized (OPEN_DATABASES) {
      for (Path openPath : OPEN_DATABASES) {
        if (openPath.equals(path)
            || (Files.exists(path) && Files.exists(openPath) && Files.isSameFile(openPath, path))) {
          throw new DatabaseBusyException("Database is already open in this JVM");
        }
      }
      OPEN_DATABASES.add(path);
    }
  }

  private static void release(Path path) {
    synchronized (OPEN_DATABASES) {
      OPEN_DATABASES.remove(path);
    }
  }

  private static void syncParentOnLinux(Path path) throws IOException {
    if ("Linux".equalsIgnoreCase(System.getProperty("os.name"))) {
      Path parent = path.getParent();
      if (parent == null) {
        throw new IOException("Database path has no parent directory: " + path);
      }

      try (FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
        directory.force(true);
      }
    }
  }

  private static void closeAfterFailure(FileIO file, Throwable failure) {
    if (file == null) {
      return;
    }
    try {
      file.close();
    } catch (IOException e) {
      failure.addSuppressed(e);
    }
  }
}
