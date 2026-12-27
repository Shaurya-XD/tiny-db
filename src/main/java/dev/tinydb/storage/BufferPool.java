package dev.tinydb.storage;

import dev.tinydb.common.TransactionTooLargeException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Fixed-capacity, single-threaded cache of allocated data pages. */
public final class BufferPool {

  private final Pager pager; // Reads database pages from the storage
  private final int capacity;
  private final Map<Long, Frame> frames = new HashMap<>();

  // Only clean, unpinned frames belong in this list.
  private Frame oldest;
  private Frame newest;

  private BufferPool(Pager pager, int capacity) {
    this.pager = pager;
    this.capacity = capacity;
  }

  /** Creates an empty pool. Use Config.bufferPoolPages() for the configured capacity. */
  public static BufferPool create(Pager pager, int capacity) {
    Objects.requireNonNull(pager, "pager");
    if (capacity <= 0) {
      throw new IllegalArgumentException("Buffer pool capacity must be positive");
    }
    return new BufferPool(pager, capacity);
  }

  /** Pins an allocated data page until the returned handle is closed. */
  public PageRef pin(long pageNumber) {
    Frame resident = frames.get(pageNumber);
    if (resident != null) {
      if (resident.pinCount == 0 && !resident.dirty) {
        unlink(resident);
      }
      resident.pinCount = Math.incrementExact(resident.pinCount);
      return new PageRef(this, resident);
    }

    Frame victim = victimForMiss();

    // Validate the incoming page before dropping any existing frame.
    Page page = pager.readPage(pageNumber);
    requireDataPage(page);

    if (victim != null) {
      unlink(victim);
      frames.remove(victim.pageNumber);
    }

    Frame loaded = new Frame(pageNumber, page);
    frames.put(pageNumber, loaded);
    return new PageRef(this, loaded);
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

  /** Drops uncommitted page images so future pins reload their original bytes. */
  public void discardDirtyPages() {
    assertNoPins();

    // Dirty frames are absent from the eviction list, so only the map changes.
    frames.values().removeIf(frame -> frame.dirty);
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

    private int pinCount = 1; // Number of active references currently using this page.
    private boolean dirty; // Whether the page has been modified.
    private Frame previous; // For double linked list
    private Frame next; // For double linked list

    private Frame(long pageNumber, Page page) {
      this.pageNumber = pageNumber;
      this.page = page;
    }
  }
}
