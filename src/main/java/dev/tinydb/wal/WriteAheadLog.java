package dev.tinydb.wal;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.StorageException;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.Page;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/** Single-writer WAL and index of the latest committed page images. */
public final class WriteAheadLog {

  private static final SecureRandom SALT_RANDOM = new SecureRandom();
  private final FileIO file;
  private final Map<Long, Long> index = new HashMap<>();

  private long salt;
  private long committedEnd = WalFormat.HEADER_BYTES;
  private long committedPageCount;
  private boolean failed;

  private WriteAheadLog(FileIO file) {
    this.file = Objects.requireNonNull(file, "file");
  }

  /** Opens the WAL and discards any incomplete or invalid transaction at the tail. */
  public static WriteAheadLog open(FileIO file) {
    WriteAheadLog wal = new WriteAheadLog(file);
    try {
      long size = file.size();
      if (size < WalFormat.HEADER_BYTES) {
        wal.reset();
        return wal;
      }

      byte[] header = new byte[WalFormat.HEADER_BYTES];
      file.readFully(0, ByteBuffer.wrap(header));

      try {
        wal.salt = WalFormat.decodeHeader(header);
      } catch (CorruptionException e) {
        // An interrupted header initialization can leave a header-sized file.
        if (size != WalFormat.HEADER_BYTES) {
          throw e;
        }
        wal.reset();
        return wal;
      }

      wal.recover(size);
      return wal;
    } catch (IOException e) {
      throw new StorageException("Could not open the write-ahead log", e);
    }
  }

  /** Appends and syncs one nonempty transaction before publishing its page offsets. */
  public void commit(Map<Long, Page> dirtyPages, long databasePageCount) {
    checkUsable();
    if (databasePageCount <= 0
        || databasePageCount > WalFormat.MAX_DATABASE_PAGES
        || databasePageCount < committedPageCount) {
      throw new IllegalArgumentException("Invalid committed database page count");
    }
    if (dirtyPages.isEmpty()) {
      throw new IllegalArgumentException("A WAL commit requires at least one page image");
    }

    // Validate the entire transaction before writing its first frame.
    Map<Long, Page> pages = new TreeMap<>(dirtyPages);
    for (var entry : pages.entrySet()) {
      long pageNumber = entry.getKey();
      Page page = Objects.requireNonNull(entry.getValue(), "page image");
      if (pageNumber < 0
          || pageNumber >= databasePageCount
          || !WalFormat.hasExpectedPageType(pageNumber, page)) {
        throw new IllegalArgumentException("Invalid WAL page image at page " + pageNumber);
      }
    }

    long bytesToAppend = (long) pages.size() * WalFormat.FRAME_BYTES;
    if (committedEnd > Long.MAX_VALUE - bytesToAppend) {
      throw new StorageException("WAL has reached its maximum size");
    }

    Map<Long, Long> pending = new HashMap<>();
    long offset = committedEnd;
    int remaining = pages.size();

    try {
      for (var entry : pages.entrySet()) {
        long pageNumber = entry.getKey();
        // Only the final frame carries the commit marker.
        long marker = --remaining == 0 ? databasePageCount : 0;
        byte[] bytes = WalFormat.encodeFrame(pageNumber, marker, salt, entry.getValue());

        file.writeFully(offset, ByteBuffer.wrap(bytes));
        pending.put(pageNumber, offset);
        offset += WalFormat.FRAME_BYTES;
      }
      file.sync();
    } catch (IOException e) {
      failed = true;
      throw new StorageException("WAL commit I/O failed. Commit outcome is uncertain.", e);
    }

    index.putAll(pending);
    committedEnd = offset;
    committedPageCount = databasePageCount;
  }

  /** Returns the newest committed image of the page, if this WAL contains one. */
  public Optional<Page> readCommittedPage(long pageNumber) {
    checkUsable();
    Long offset = index.get(pageNumber);
    if (offset == null) {
      return Optional.empty();
    }

    try {
      WalFormat.Frame frame = readFrame(offset);
      if (frame.pageNumber() != pageNumber) {
        throw new CorruptionException("WAL index points to a different page at " + offset);
      }
      return Optional.of(frame.page());
    } catch (EOFException e) {
      throw new CorruptionException("Truncated committed WAL frame at " + offset);
    } catch (IOException e) {
      throw new StorageException("Could not read committed WAL page " + pageNumber, e);
    }
  }

  /** Returns the page count recorded by the latest commit, or zero for an empty WAL. */
  public long committedPageCount() {
    checkUsable();
    return committedPageCount;
  }

  /** Replays committed images, syncs the database, and then starts a new WAL generation. */
  public void checkpoint(FileIO database) {
    checkUsable();
    if (database == file) {
      throw new IllegalArgumentException("Checkpoint requires a separate database file");
    }
    if (committedPageCount == 0) {
      return;
    }

    try {
      for (long pageNumber : index.keySet()) {
        Page page = readCommittedPage(pageNumber).orElseThrow();
        database.writeFully(pageNumber * Page.SIZE_BYTES, ByteBuffer.wrap(page.encode()));
      }

      long expectedSize = committedPageCount * Page.SIZE_BYTES;
      if (database.size() != expectedSize) {
        throw new CorruptionException("Checkpoint database size disagrees with WAL commit");
      }
      database.sync();
    } catch (IOException e) {
      throw new StorageException("Could not write or sync the database during checkpoint", e);
    }

    try {
      reset();
    } catch (IOException e) {
      failed = true;
      throw new StorageException("Database synced, but WAL reset failed", e);
    }
  }

  private void recover(long size) throws IOException {
    Map<Long, Long> pending = new HashMap<>();
    long largestPage = -1;
    long offset = WalFormat.HEADER_BYTES;

    while (offset <= size - WalFormat.FRAME_BYTES) {
      WalFormat.Frame frame;
      try {
        frame = readFrame(offset);
      } catch (EOFException | CorruptionException e) {
        break;
      }

      long frameEnd = offset + WalFormat.FRAME_BYTES;
      pending.put(frame.pageNumber(), offset);
      largestPage = Math.max(largestPage, frame.pageNumber());

      long marker = frame.commitPageCount();
      if (marker != 0) {
        if (marker <= largestPage || marker < committedPageCount) {
          break;
        }

        // Only a valid final marker makes the pending offsets visible.
        index.putAll(pending);
        pending.clear();
        largestPage = -1;
        committedEnd = frameEnd;
        committedPageCount = marker;
      }

      offset = frameEnd;
    }

    if (size != committedEnd) {
      // Persist tail removal before a later commit can append over it.
      file.truncate(committedEnd);
      file.sync();
    }
  }

  private WalFormat.Frame readFrame(long offset) throws IOException {
    byte[] bytes = new byte[WalFormat.FRAME_BYTES];
    file.readFully(offset, ByteBuffer.wrap(bytes));
    return WalFormat.decodeFrame(bytes, salt);
  }

  private void reset() throws IOException {
    // Persist an empty file before writing a header for the new generation.
    file.truncate(0);
    file.sync();

    long nextSalt = SALT_RANDOM.nextLong();
    file.writeFully(0, ByteBuffer.wrap(WalFormat.encodeHeader(nextSalt)));
    file.sync();

    salt = nextSalt;
    index.clear();
    committedEnd = WalFormat.HEADER_BYTES;
    committedPageCount = 0;
  }

  private void checkUsable() {
    if (failed) {
      throw new StorageException("Reopen the write-ahead log after a failed WAL write or sync");
    }
  }
}
