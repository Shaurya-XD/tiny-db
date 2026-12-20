package dev.tinydb.storage;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.StorageException;
import dev.tinydb.io.FileIO;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Reads, writes, and allocates fixed-size database pages through a borrowed FileIO. */
public final class Pager {

  private final FileIO file;
  private FileHeader header;
  private boolean failed;

  private Pager(FileIO file, FileHeader header) {
    this.file = file;
    this.header = header;
  }

  /**
   * Initializes a zero-length file or validates an existing database. The caller owns the file and
   * must keep it open while using the pager.
   */
  public static Pager open(FileIO file) {
    long size;
    try {
      size = file.size();
    } catch (IOException e) {
      throw new StorageException("Could not read database file size", e);
    }

    if (size == 0) {
      Pager pager = new Pager(file, FileHeader.empty());
      pager.writeImage(0, pager.header.toPage());
      return pager;
    }
    if (size % Page.SIZE_BYTES != 0) {
      throw new CorruptionException("Database file size is not a whole number of pages: " + size);
    }

    FileHeader header = FileHeader.fromPage(readImage(file, 0));
    if (header.pageCount() != size / Page.SIZE_BYTES) {
      throw new CorruptionException("Database header page count does not match the file size");
    }

    Pager pager = new Pager(file, header);
    pager.validateFreeList();
    return pager;
  }

  /** Returns the current metadata, including the page count and free-list head. */
  public FileHeader header() {
    checkUsable();
    return header;
  }

  /** Reads and verifies a physical page, including header and free pages. */
  public Page readPage(long pageNumber) {
    checkUsable();
    if (pageNumber < 0 || pageNumber >= header.pageCount()) {
      throw new IllegalArgumentException("Page number is outside the database: " + pageNumber);
    }

    Page page = readImage(file, pageNumber);
    if ((pageNumber == 0) != (page.type() == PageType.HEADER)) {
      throw new CorruptionException(
          "Unexpected page type at page " + pageNumber + ": " + page.type());
    }
    return page;
  }

  /** Replaces an existing allocated data page. Page zero and free pages are managed internally. */
  public void writePage(long pageNumber, Page page) {
    checkDataPageType(page);
    checkAllocatedPage(pageNumber);
    writeImage(pageNumber, page);
  }

  /** Stores a new data page, taking a free page before extending the file. */
  public long allocatePage(Page page) {
    checkUsable();
    checkDataPageType(page);

    long pageNumber = header.freeListHead();
    FileHeader nextHeader;
    if (pageNumber == 0) {
      if (header.pageCount() == Long.MAX_VALUE / Page.SIZE_BYTES) {
        throw new StorageException("Database has reached its maximum page count");
      }

      // The current count is also the number of the next page to append.
      pageNumber = header.pageCount();
      nextHeader = new FileHeader(pageNumber + 1, 0, header.catalogRootPage());
    } else {
      long nextFreePage = freeSuccessor(pageNumber);
      nextHeader = new FileHeader(header.pageCount(), nextFreePage, header.catalogRootPage());
    }

    writeImage(pageNumber, page);
    writeHeader(nextHeader);
    return pageNumber;
  }

  /** Pushes an allocated data page onto the free list without shrinking the file. */
  public void freePage(long pageNumber) {
    checkAllocatedPage(pageNumber);
    if (pageNumber == header.catalogRootPage()) {
      throw new IllegalArgumentException("Cannot free the current catalog root");
    }

    // The old head becomes the successor of the page we are freeing.
    ByteBuffer payload = ByteBuffer.allocate(Long.BYTES);
    payload.putLong(header.freeListHead());
    payload.flip();

    Page freePage = Page.create(PageType.FREE, payload);
    FileHeader nextHeader =
        new FileHeader(header.pageCount(), pageNumber, header.catalogRootPage());

    writeImage(pageNumber, freePage);
    writeHeader(nextHeader);
  }

  /** Requests a flush of the underlying file. */
  public void sync() {
    checkUsable();
    try {
      file.sync();
    } catch (IOException e) {
      failed = true;
      throw new StorageException("Could not sync the database file", e);
    }
  }

  private static Page readImage(FileIO file, long pageNumber) {
    byte[] image = new byte[Page.SIZE_BYTES];
    try {
      file.readFully(pageNumber * Page.SIZE_BYTES, ByteBuffer.wrap(image));
    } catch (EOFException e) {
      throw new CorruptionException("Truncated database page " + pageNumber);
    } catch (IOException e) {
      throw new StorageException("Could not read database page " + pageNumber, e);
    }
    return Page.decode(image);
  }

  private void writeImage(long pageNumber, Page page) {
    try {
      file.writeFully(pageNumber * Page.SIZE_BYTES, ByteBuffer.wrap(page.encode()));
    } catch (IOException e) {
      // The write may have partially changed the file. Stop using this pager.
      failed = true;
      throw new StorageException("Could not write database page " + pageNumber, e);
    }
  }

  private void writeHeader(FileHeader nextHeader) {
    writeImage(0, nextHeader.toPage());
    header = nextHeader;
  }

  private void checkAllocatedPage(long pageNumber) {
    checkUsable();
    if (pageNumber == 0) {
      throw new IllegalArgumentException("Page zero is reserved for the database header");
    }
    if (readPage(pageNumber).type() == PageType.FREE) {
      throw new IllegalArgumentException("Page is already free: " + pageNumber);
    }
  }

  private static void checkDataPageType(Page page) {
    if (page.type() != PageType.BTREE_INTERNAL && page.type() != PageType.BTREE_LEAF) {
      throw new IllegalArgumentException("Expected a data page, got " + page.type());
    }
  }

  private long freeSuccessor(long pageNumber) {
    if (pageNumber == 0) {
      return 0;
    }
    if (pageNumber == header.catalogRootPage()) {
      throw new CorruptionException("Free list contains the catalog root");
    }

    Page page = readPage(pageNumber);
    if (page.type() != PageType.FREE) {
      throw new CorruptionException("Free list points to a non-free page: " + pageNumber);
    }

    long next = page.payload().getLong();
    if (next < 0 || next >= header.pageCount()) {
      throw new CorruptionException("Invalid next free page number: " + next);
    }
    return next;
  }

  private void validateFreeList() {
    long slow = header.freeListHead();
    long fast = slow;

    // Follow every link and use two cursors to detect a cycle in constant extra space.
    while (fast != 0) {
      slow = freeSuccessor(slow);
      fast = freeSuccessor(freeSuccessor(fast));
      if (fast != 0 && slow == fast) {
        throw new CorruptionException("Cycle in the database free list");
      }
    }
  }

  private void checkUsable() {
    if (failed) {
      throw new StorageException("Pager is unusable after a failed write or sync");
    }
  }
}
