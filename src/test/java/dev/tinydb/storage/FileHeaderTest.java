package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.tinydb.common.CorruptionException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class FileHeaderTest {

  @Test
  void roundTripsMetadataAtTheDocumentedOffsets() {
    FileHeader header = new FileHeader(30, 7, 12);
    byte[] encoded = header.toPage().encode();
    ByteBuffer image = ByteBuffer.wrap(encoded);

    assertEquals(1, Byte.toUnsignedInt(image.get(0)));
    assertEquals(0x54494E59, image.getInt(8));
    assertEquals(1, image.getInt(12));
    assertEquals(4_096, image.getInt(16));
    assertEquals(30L, image.getLong(20));
    assertEquals(7L, image.getLong(28));
    assertEquals(12L, image.getLong(36));

    assertEquals(header, FileHeader.fromPage(Page.decode(encoded)));
  }

  @Test
  void emptyDatabaseHasOnlyPageZeroAndNoReferences() {
    assertEquals(new FileHeader(1, 0, 0), FileHeader.empty());
  }

  @Test
  void rejectsAHeaderWithTheWrongPageType() {
    Page page = Page.create(PageType.FREE, ByteBuffer.allocate(0));

    assertThrows(CorruptionException.class, () -> FileHeader.fromPage(page));
  }

  @Test
  void rejectsInvalidMagicVersionAndPageSize() {
    assertThrows(
        CorruptionException.class, () -> FileHeader.fromPage(headerPage(0, 1, 4_096, 1, 0, 0)));
    assertThrows(
        CorruptionException.class,
        () -> FileHeader.fromPage(headerPage(0x54494E59, 2, 4_096, 1, 0, 0)));
    assertThrows(
        CorruptionException.class,
        () -> FileHeader.fromPage(headerPage(0x54494E59, 1, 8_192, 1, 0, 0)));
  }

  @Test
  void rejectsInvalidPageCountsAndReferences() {
    assertThrows(IllegalArgumentException.class, () -> new FileHeader(0, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new FileHeader(Long.MAX_VALUE, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new FileHeader(3, 3, 0));
    assertThrows(IllegalArgumentException.class, () -> new FileHeader(3, 0, -1));
    assertThrows(IllegalArgumentException.class, () -> new FileHeader(3, 1, 1));

    // A valid CRC does not make an out-of-range page reference valid.
    Page badHeader = headerPage(0x54494E59, 1, 4_096, 3, 0, 3);
    assertThrows(CorruptionException.class, () -> FileHeader.fromPage(badHeader));
  }

  @Test
  void rejectsNonzeroHeaderPadding() {
    ByteBuffer payload = ByteBuffer.allocate(37);
    payload.put(FileHeader.empty().toPage().payload().limit(36));
    payload.put((byte) 1);
    payload.flip();

    Page page = Page.create(PageType.HEADER, payload);
    assertThrows(CorruptionException.class, () -> FileHeader.fromPage(page));
  }

  private static Page headerPage(
      int magic, int version, int pageSize, long pageCount, long freeHead, long catalogRoot) {
    ByteBuffer payload = ByteBuffer.allocate(36);
    payload.putInt(magic).putInt(version).putInt(pageSize);
    payload.putLong(pageCount).putLong(freeHead).putLong(catalogRoot);
    payload.flip();

    return Page.create(PageType.HEADER, payload);
  }
}
