package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.StorageException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PagerTest {

  @TempDir Path tempDir;

  @Test
  void initializesWritesAndReopensARealFile() throws IOException {
    Path path = tempDir.resolve("pager.tdb");

    try (FileIO file = FileChannelIO.open(path)) {
      Pager pager = Pager.open(file);
      assertEquals(FileHeader.empty(), pager.header());
      assertEquals(PageType.HEADER, pager.readPage(0).type());

      long pageNumber = pager.allocatePage(dataPage(10));
      assertEquals(1L, pageNumber);
      pager.writePage(pageNumber, dataPage(20));
      pager.sync();
    }

    try (FileIO file = FileChannelIO.open(path)) {
      Pager pager = Pager.open(file);
      assertEquals(2L, pager.header().pageCount());
      assertEquals(2L * Page.SIZE_BYTES, file.size());
      assertEquals(20, pager.readPage(1).payload().getInt());
    }
  }

  @Test
  void reusesFreedPagesInLastInFirstOutOrderWithoutGrowingTheFile() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      long originalSize = file.size();

      pager.freePage(first);
      pager.freePage(second);
      assertEquals(second, pager.header().freeListHead());
      assertEquals(first, pager.readPage(second).payload().getLong());

      // Read page zero and the free-list links back through FileIO.
      Pager reopened = Pager.open(file);
      assertEquals(second, reopened.allocatePage(dataPage(30)));
      assertEquals(first, reopened.allocatePage(dataPage(40)));
      assertEquals(0L, reopened.header().freeListHead());
      assertEquals(originalSize, file.size());
      assertEquals(30, reopened.readPage(second).payload().getInt());
      assertEquals(40, reopened.readPage(first).payload().getInt());
    }
  }

  @Test
  void rejectsOutOfRangePagesAndProtectsPagerManagedPages() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long pageNumber = pager.allocatePage(dataPage(10));

      assertThrows(IllegalArgumentException.class, () -> pager.readPage(-1));
      assertThrows(IllegalArgumentException.class, () -> pager.readPage(2));
      assertThrows(IllegalArgumentException.class, () -> pager.writePage(0, dataPage(20)));
      assertThrows(IllegalArgumentException.class, () -> pager.freePage(0));
      assertThrows(IllegalArgumentException.class, () -> pager.allocatePage(freePage(0)));

      pager.freePage(pageNumber);
      assertThrows(IllegalArgumentException.class, () -> pager.freePage(pageNumber));
      assertThrows(IllegalArgumentException.class, () -> pager.writePage(pageNumber, dataPage(20)));
      assertEquals(pageNumber, pager.header().freeListHead());
    }
  }

  @Test
  void detectsCorruptionWhenReadingAPageThroughFileIo() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long pageNumber = pager.allocatePage(dataPage(10));

      // The last byte was zero. Change it without updating the stored CRC.
      long lastByteOffset = (pageNumber + 1) * Page.SIZE_BYTES - 1;
      file.writeFully(lastByteOffset, ByteBuffer.wrap(new byte[] {1}));

      assertThrows(CorruptionException.class, () -> pager.readPage(pageNumber));
    }
  }

  @Test
  void rejectsFileLengthsThatDisagreeWithTheFormat() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      writeRawPage(file, 0, new FileHeader(2, 0, 0).toPage());
      assertThrows(CorruptionException.class, () -> Pager.open(file));
    }

    try (FileIO file = new SimulatedDisk()) {
      file.writeFully(0, ByteBuffer.wrap(new byte[] {1}));
      assertThrows(CorruptionException.class, () -> Pager.open(file));
    }
  }

  @Test
  void rejectsAFreeListCycleOnOpen() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      writeRawPage(file, 0, new FileHeader(3, 1, 0).toPage());
      writeRawPage(file, 1, freePage(2));
      writeRawPage(file, 2, freePage(1));

      assertThrows(CorruptionException.class, () -> Pager.open(file));
    }
  }

  @Test
  void rejectsAnOutOfRangeFreeListLinkOnOpen() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      writeRawPage(file, 0, new FileHeader(2, 1, 0).toPage());
      writeRawPage(file, 1, freePage(2));

      assertThrows(CorruptionException.class, () -> Pager.open(file));
    }
  }

  @Test
  void preservesTheIoCauseAndStopsAfterAFailedWrite() throws IOException {
    FileIO file = new SimulatedDisk();
    Pager pager;
    try (file) {
      pager = Pager.open(file);
    }

    // Appending reaches the write path directly. The borrowed file is now closed.
    StorageException failure =
        assertThrows(StorageException.class, () -> pager.allocatePage(dataPage(10)));

    assertInstanceOf(ClosedChannelException.class, failure.getCause());
    assertThrows(StorageException.class, pager::header);
  }

  private static Page dataPage(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value);
    payload.flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }

  private static Page freePage(long next) {
    ByteBuffer payload = ByteBuffer.allocate(Long.BYTES);
    payload.putLong(next);
    payload.flip();
    return Page.create(PageType.FREE, payload);
  }

  private static void writeRawPage(FileIO file, long pageNumber, Page page) throws IOException {
    file.writeFully(pageNumber * Page.SIZE_BYTES, ByteBuffer.wrap(page.encode()));
  }
}
