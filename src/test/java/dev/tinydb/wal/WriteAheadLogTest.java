package dev.tinydb.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.StorageException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.FileHeader;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import dev.tinydb.storage.Pager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteAheadLogTest {

  @TempDir Path tempDir;

  @Test
  void reopensTheNewestCommittedImageForEachPage() throws IOException {
    Path path = tempDir.resolve("tiny.wal");
    try (FileIO file = FileChannelIO.open(path)) {
      WriteAheadLog wal = WriteAheadLog.open(file);
      wal.commit(Map.of(1L, page(10), 2L, page(20)), 3);
      wal.commit(Map.of(1L, page(11)), 3);

      assertEquals(11, readValue(wal, 1));
    }

    try (FileIO file = FileChannelIO.open(path)) {
      WriteAheadLog wal = WriteAheadLog.open(file);

      assertEquals(3L, wal.committedPageCount());
      assertEquals(11, readValue(wal, 1));
      assertEquals(20, readValue(wal, 2));
      assertTrue(wal.readCommittedPage(0).isEmpty());
    }
  }

  @Test
  void removesAnUncommittedFrameAndATruncatedTailBeforeAppending() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(file);
      wal.commit(Map.of(1L, page(10)), 3);
      long committedEnd = file.size();
      long salt = readSalt(file);

      // The first frame reached disk, but the final commit frame is incomplete.
      append(file, WalFormat.encodeFrame(1, 0, salt, page(99)));
      byte[] lastFrame = WalFormat.encodeFrame(2, 3, salt, page(88));
      file.writeFully(file.size(), ByteBuffer.wrap(lastFrame, 0, lastFrame.length - 1));

      WriteAheadLog reopened = WriteAheadLog.open(file);
      assertEquals(committedEnd, file.size());
      assertEquals(10, readValue(reopened, 1));
      assertTrue(reopened.readCommittedPage(2).isEmpty());

      reopened.commit(Map.of(2L, page(20)), 3);
      WriteAheadLog again = WriteAheadLog.open(file);
      assertEquals(10, readValue(again, 1));
      assertEquals(20, readValue(again, 2));
    }
  }

  @Test
  void rejectsTheWholePendingTransactionWhenItsCommitFrameHasABadChecksum() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(file);
      wal.commit(Map.of(1L, page(10)), 3);
      long committedEnd = file.size();
      long salt = readSalt(file);

      append(file, WalFormat.encodeFrame(1, 0, salt, page(99)));
      byte[] bad = WalFormat.encodeFrame(2, 3, salt, page(88));
      bad[bad.length - 1] ^= 1;
      append(file, bad);

      WriteAheadLog reopened = WriteAheadLog.open(file);

      assertEquals(committedEnd, file.size());
      assertEquals(10, readValue(reopened, 1));
      assertTrue(reopened.readCommittedPage(2).isEmpty());
    }
  }

  @Test
  void stopsAtAFrameFromAnotherGeneration() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(file);
      wal.commit(Map.of(1L, page(10)), 3);
      long committedEnd = file.size();
      long salt = readSalt(file);

      // The old frame's checksum is valid, but its salt is different.
      append(file, WalFormat.encodeFrame(1, 3, salt ^ 1, page(99)));
      append(file, WalFormat.encodeFrame(2, 3, salt, page(20)));

      WriteAheadLog reopened = WriteAheadLog.open(file);

      assertEquals(committedEnd, file.size());
      assertEquals(10, readValue(reopened, 1));
      assertTrue(reopened.readCommittedPage(2).isEmpty());
    }
  }

  @Test
  void rejectsADamagedHeaderWhenTheWalContainsFrames() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(file);
      wal.commit(Map.of(1L, page(10)), 2);
      file.writeFully(0, ByteBuffer.wrap(new byte[] {0}));

      assertThrows(CorruptionException.class, () -> WriteAheadLog.open(file));
    }
  }

  @Test
  void checkpointReplaysTheNewestImagesAndResetsTheWal() throws IOException {
    try (FileIO log = new SimulatedDisk();
        FileIO database = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(log);
      wal.commit(Map.of(0L, new FileHeader(2, 0, 0).toPage(), 1L, page(10)), 2);
      wal.commit(Map.of(1L, page(11)), 2);

      wal.checkpoint(database);

      Pager pager = Pager.open(database);
      assertEquals(11, pager.readPage(1).payload().getInt());
      assertEquals(WalFormat.HEADER_BYTES, log.size());
      assertEquals(0L, wal.committedPageCount());
      assertTrue(WriteAheadLog.open(log).readCommittedPage(1).isEmpty());
    }
  }

  @Test
  void checkpointKeepsTheLogWhenDatabaseSyncFailsAndCanRetry() throws IOException {
    try (FileIO log = new SimulatedDisk();
        FileIO database = new SimulatedDisk()) {
      WriteAheadLog wal = WriteAheadLog.open(log);
      wal.commit(Map.of(0L, new FileHeader(2, 0, 0).toPage(), 1L, page(10)), 2);
      long committedEnd = log.size();

      assertThrows(StorageException.class, () -> wal.checkpoint(new FailsOnSync(database)));

      assertEquals(committedEnd, log.size());
      WriteAheadLog reopened = WriteAheadLog.open(log);
      assertEquals(10, readValue(reopened, 1));

      reopened.checkpoint(database);
      assertEquals(10, Pager.open(database).readPage(1).payload().getInt());
      assertEquals(WalFormat.HEADER_BYTES, log.size());
    }
  }

  private static void append(FileIO file, byte[] bytes) throws IOException {
    file.writeFully(file.size(), ByteBuffer.wrap(bytes));
  }

  private static long readSalt(FileIO file) throws IOException {
    byte[] bytes = new byte[WalFormat.HEADER_BYTES];
    file.readFully(0, ByteBuffer.wrap(bytes));
    return WalFormat.decodeHeader(bytes);
  }

  private static int readValue(WriteAheadLog wal, long pageNumber) {
    return wal.readCommittedPage(pageNumber).orElseThrow().payload().getInt();
  }

  private static Page page(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value).flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }

  /** Allows page writes and injects a failure at sync. */
  private record FailsOnSync(FileIO delegate) implements FileIO {

    @Override
    public void readFully(long offset, ByteBuffer destination) throws IOException {
      delegate.readFully(offset, destination);
    }

    @Override
    public void writeFully(long offset, ByteBuffer source) throws IOException {
      delegate.writeFully(offset, source);
    }

    @Override
    public long size() throws IOException {
      return delegate.size();
    }

    @Override
    public void truncate(long size) throws IOException {
      delegate.truncate(size);
    }

    @Override
    public void sync() throws IOException {
      throw new IOException("Injected database sync failure");
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }
}
