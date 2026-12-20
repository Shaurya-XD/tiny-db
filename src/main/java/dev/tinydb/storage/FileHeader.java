package dev.tinydb.storage;

import static java.nio.ByteOrder.BIG_ENDIAN;

import dev.tinydb.common.CorruptionException;
import java.nio.ByteBuffer;

/** Metadata stored in database page zero. */
public record FileHeader(long pageCount, long freeListHead, long catalogRootPage) {

  private static final int MAGIC = 0x54494E59; // ASCII "TINY"
  private static final int VERSION = 1;
  private static final int HEADER_FIELDS_BYTES = 3 * Integer.BYTES + 3 * Long.BYTES;
  private static final long MAX_PAGE_COUNT = Long.MAX_VALUE / Page.SIZE_BYTES;

  /** Validates metadata before it can be encoded. */
  public FileHeader {
    if (pageCount < 1 || pageCount > MAX_PAGE_COUNT) {
      throw new IllegalArgumentException("Invalid page count: " + pageCount);
    }
    checkPageReference("free-list head", freeListHead, pageCount);
    checkPageReference("catalog root", catalogRootPage, pageCount);
    if (freeListHead != 0 && freeListHead == catalogRootPage) {
      throw new IllegalArgumentException("The catalog root cannot also be the free-list head");
    }
  }

  /** Returns the header for a database containing just page zero. */
  public static FileHeader empty() {
    return new FileHeader(1, 0, 0);
  }

  /** Encodes the metadata as a checksummed HEADER page. */
  public Page toPage() {
    ByteBuffer payload = ByteBuffer.allocate(HEADER_FIELDS_BYTES).order(BIG_ENDIAN);
    payload.putInt(MAGIC);
    payload.putInt(VERSION);
    payload.putInt(Page.SIZE_BYTES);
    payload.putLong(pageCount);
    payload.putLong(freeListHead);
    payload.putLong(catalogRootPage);
    payload.flip();

    return Page.create(PageType.HEADER, payload);
  }

  /** Validates and reads the metadata from a checksummed page. */
  public static FileHeader fromPage(Page page) {
    if (page.type() != PageType.HEADER) {
      throw new CorruptionException("Page zero must have type HEADER");
    }

    ByteBuffer payload = page.payload();
    if (payload.getInt() != MAGIC) {
      throw new CorruptionException("Invalid database magic number");
    }
    int version = payload.getInt();
    if (version != VERSION) {
      throw new CorruptionException("Unsupported database format version: " + version);
    }
    if (payload.getInt() != Page.SIZE_BYTES) {
      throw new CorruptionException("Invalid database page size");
    }

    long pageCount = payload.getLong();
    long freeListHead = payload.getLong();
    long catalogRootPage = payload.getLong();

    while (payload.hasRemaining()) {
      if (payload.get() != 0) {
        throw new CorruptionException("Nonzero reserved byte in database header");
      }
    }

    try {
      return new FileHeader(pageCount, freeListHead, catalogRootPage);
    } catch (IllegalArgumentException e) {
      // An invalid caller argument becomes corruption when it comes from disk.
      throw new CorruptionException("Invalid database header: " + e.getMessage());
    }
  }

  private static void checkPageReference(String name, long pageNumber, long pageCount) {
    // Zero is reserved for an absent reference. All other references are inside the file.
    if (pageNumber < 0 || pageNumber >= pageCount) {
      throw new IllegalArgumentException("Invalid " + name + " page number: " + pageNumber);
    }
  }
}
