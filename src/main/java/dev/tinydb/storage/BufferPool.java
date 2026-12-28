package dev.tinydb.storage;

import dev.tinydb.common.StorageException;
import dev.tinydb.common.TransactionTooLargeException;
import dev.tinydb.wal.WriteAheadLog;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Fixed-capacity, single-threaded cache with one pending write set. */
public final class BufferPool {

  private final Pager pager;
  private final WriteAheadLog wal;
  private final int capacity;
  private final Map<Long, Frame> frames = new HashMap<>();

  // Only clean, unpinned frames belong in this list.
  private Frame oldest;
  private Frame newest;
  private boolean failed;

  private BufferPool(Pager pager, WriteAheadLog wal, int capacity) {
    this.pager = Objects.requireNonNull(pager, "pager");
    this.wal = wal;
    if (capacity <= 0) {
      throw new IllegalArgumentException("Buffer pool capacity must be positive");
    }
    this.capacity = capacity;
  }

  /** Creates a pager-backed pool for callers that use the Phase 1 API. */
  public static BufferPool create(Pager pager, int capacity) {
    return new BufferPool(pager, null, capacity);
  }

  /** Creates a pool that reads and commits page images through the WAL. */
  public static BufferPool create(Pager pager, WriteAheadLog wal, int capacity) {
    return new BufferPool(pager, Objects.requireNonNull(wal, "wal"), capacity);
  }

  /** Pins a data page until the returned handle is closed. */
  public PageRef pin(long pageNumber) {
    checkUsable();
    Frame resident = frames.get(pageNumber);
    if (resident != null) {
      if (resident.pinCount == 0 && !resident.dirty) {
        unlink(resident);
      }
      resident.pinCount = Math.incrementExact(resident.pinCount);
      return new PageRef(this, resident);
    }

    Frame victim = victimForMiss();

    // Read and validate the incoming page before evicting a cached page.
    Page page = readCommittedPage(pageNumber);
    requireDataPage(page);

    if (victim != null) {
      unlink(victim);
      frames.remove(victim.pageNumber);
    }

    Frame loaded = new Frame(pageNumber, page);
    frames.put(pageNumber, loaded);
    return new PageRef(this, loaded);
  }

  /**
   * Commits the current write set. All page references must be closed first. Frames become clean
   * only after the WAL reports that its sync succeeded.
   */
  public void commit() {
    checkUsable();
    assertNoPins();
    if (wal == null) {
      throw new IllegalStateException("Commit requires a WAL-backed buffer pool");
    }

    Map<Long, Page> dirtyPages = new HashMap<>();
    for (Frame frame : frames.values()) {
      if (frame.dirty) {
        dirtyPages.put(frame.pageNumber, frame.page);
      }
    }
    if (dirtyPages.isEmpty()) {
      return;
    }

    try {
      // The WAL can already contain a newer committed page count than the disk header.
      long pageCount = Math.max(pager.header().pageCount(), wal.committedPageCount());
      wal.commit(dirtyPages, pageCount);
    } catch (StorageException e) {
      // A failed WAL sync can leave the transaction's outcome uncertain.
      failed = true;
      throw e;
    }

    for (Frame frame : frames.values()) {
      if (frame.dirty) {
        frame.dirty = false;
        appendMostRecent(frame);
      }
    }
  }

  /** Drops the current write set. All page references must be closed first. */
  public void rollback() {
    discardDirtyPages();
  }

  /** Fails if any caller still holds a pin. */
  public void assertNoPins() {
    for (Frame frame : frames.values()) {
      if (frame.pinCount != 0) {
        throw new IllegalStateException(
            "Page " + frame.pageNumber + " still has " + frame.pinCount + " pin(s)");
      }
    }
  }

  /** Drops uncommitted images so the next pin reloads committed data. */
  public void discardDirtyPages() {
    checkUsable();
    assertNoPins();

    // Dirty frames are outside the eviction list. Removing them only changes the map.
    frames.values().removeIf(frame -> frame.dirty);
  }

  /** Requires a settled write set before the database file is checkpointed. */
  void assertCheckpointReady() {
    checkUsable();
    assertNoPins();

    for (Frame frame : frames.values()) {
      if (frame.dirty) {
        throw new IllegalStateException("Commit or roll back dirty pages before checkpointing");
      }
    }
  }

  void replace(Frame frame, Page page) {
    requireDataPage(page);
    frame.page = page;
    frame.dirty = true;
  }

  void unpin(Frame frame) {
    frame.pinCount--;
    if (frame.pinCount == 0 && !frame.dirty) {
      appendMostRecent(frame);
    }
  }

  private Page readCommittedPage(long pageNumber) {
    if (wal == null) {
      return pager.readPage(pageNumber);
    }
    return wal.readCommittedPage(pageNumber).orElseGet(() -> pager.readPage(pageNumber));
  }

  private void checkUsable() {
    if (failed) {
      throw new StorageException(
          "Buffer pool is unusable after a failed commit. Reopen the WAL and buffer pool.");
    }
  }

  private Frame victimForMiss() {
    if (frames.size() < capacity) {
      return null;
    }
    if (oldest != null) {
      return oldest;
    }

    for (Frame frame : frames.values()) {
      if (!frame.dirty) {
        throw new IllegalStateException("Buffer pool is full and all clean pages are pinned");
      }
    }
    throw new TransactionTooLargeException("Buffer pool is full of uncommitted dirty pages");
  }

  private void appendMostRecent(Frame frame) {
    frame.previous = newest;
    if (newest == null) {
      oldest = frame;
    } else {
      newest.next = frame;
    }
    newest = frame;
  }

  private void unlink(Frame frame) {
    if (frame.previous == null) {
      oldest = frame.next;
    } else {
      frame.previous.next = frame.next;
    }

    if (frame.next == null) {
      newest = frame.previous;
    } else {
      frame.next.previous = frame.previous;
    }

    frame.previous = null;
    frame.next = null;
  }

  private static void requireDataPage(Page page) {
    Objects.requireNonNull(page, "page");
    if (page.type() == PageType.HEADER || page.type() == PageType.FREE) {
      throw new IllegalArgumentException("Buffer pool requires a data page, got " + page.type());
    }
  }

  /** Pin handles share the image in a resident frame. */
  static final class Frame {
    final long pageNumber;
    Page page;

    private int pinCount = 1;
    private boolean dirty;
    private Frame previous;
    private Frame next;

    private Frame(long pageNumber, Page page) {
      this.pageNumber = pageNumber;
      this.page = page;
    }
  }
}
