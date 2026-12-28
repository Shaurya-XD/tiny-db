package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.StorageException;
import dev.tinydb.common.TransactionTooLargeException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileIO;
import dev.tinydb.wal.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class BufferPoolWalTest {

  @Test
  void commitMakesAPageEvictableAndReloadsTheWalImage() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long first = pager.allocatePage(page(10));
      long second = pager.allocatePage(page(20));
      WriteAheadLog wal = WriteAheadLog.open(log);
      BufferPool pool = BufferPool.create(pager, wal, 1);

      replace(pool, first, 11);
      assertEquals(11, read(pool, first));
      assertTrue(wal.readCommittedPage(first).isEmpty());
      assertEquals(10, pager.readPage(first).payload().getInt());
      assertThrows(TransactionTooLargeException.class, () -> read(pool, second));

      pool.commit();

      // With only one frame, reading the second page evicts the first.
      assertEquals(20, read(pool, second));
      assertEquals(11, read(pool, first));
      assertEquals(10, pager.readPage(first).payload().getInt());

      BufferPool reopened = BufferPool.create(Pager.open(database), WriteAheadLog.open(log), 1);
      assertEquals(11, read(reopened, first));
    }
  }

  @Test
  void commitsMultipleDirtyPagesTogether() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long first = pager.allocatePage(page(10));
      long second = pager.allocatePage(page(20));
      BufferPool pool = BufferPool.create(pager, WriteAheadLog.open(log), 2);

      replace(pool, first, 11);
      replace(pool, second, 21);
      pool.commit();

      WriteAheadLog recovered = WriteAheadLog.open(log);
      assertEquals(11, recovered.readCommittedPage(first).orElseThrow().payload().getInt());
      assertEquals(21, recovered.readCommittedPage(second).orElseThrow().payload().getInt());
      assertEquals(pager.header().pageCount(), recovered.committedPageCount());
    }
  }

  @Test
  void rollbackReloadsThePreviousWalImageAndFallsBackToTheDatabase() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long first = pager.allocatePage(page(10));
      long second = pager.allocatePage(page(20));
      WriteAheadLog wal = WriteAheadLog.open(log);
      BufferPool pool = BufferPool.create(pager, wal, 2);

      replace(pool, first, 11);
      pool.commit();
      long committedLogSize = log.size();

      replace(pool, first, 99);
      replace(pool, second, 88);
      assertEquals(99, read(pool, first));
      assertEquals(88, read(pool, second));

      pool.rollback();

      assertEquals(11, read(pool, first));
      assertEquals(20, read(pool, second));
      assertEquals(committedLogSize, log.size());
      assertTrue(wal.readCommittedPage(second).isEmpty());
    }
  }

  @Test
  void commitAndRollbackRequireClosedPageReferences() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long number = pager.allocatePage(page(10));
      WriteAheadLog wal = WriteAheadLog.open(log);
      BufferPool pool = BufferPool.create(pager, wal, 1);
      long emptyLogSize = log.size();

      try (PageRef ref = pool.pin(number)) {
        ref.replace(page(11));

        assertThrows(IllegalStateException.class, pool::commit);
        assertThrows(IllegalStateException.class, pool::rollback);
        assertEquals(11, ref.page().payload().getInt());
        assertEquals(emptyLogSize, log.size());
      }

      pool.commit();
      assertEquals(11, wal.readCommittedPage(number).orElseThrow().payload().getInt());
    }
  }

  @Test
  void emptyCommitAndRollbackLeaveTheLogUnchanged() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long number = pager.allocatePage(page(10));
      WriteAheadLog wal = WriteAheadLog.open(log);
      BufferPool pool = BufferPool.create(pager, wal, 1);
      long emptyLogSize = log.size();

      assertEquals(10, read(pool, number));
      pool.commit();
      pool.rollback();

      assertEquals(emptyLogSize, log.size());
      assertEquals(0L, wal.committedPageCount());
      assertEquals(10, read(pool, number));
    }
  }

  @Test
  void syncFailureRequiresReopeningThePoolAndWal() throws IOException {
    try (FileIO database = new SimulatedDisk();
        FileIO log = new SimulatedDisk()) {
      Pager pager = Pager.open(database);
      long number = pager.allocatePage(page(10));

      // Initialize the header before injecting failure at the next WAL sync.
      WriteAheadLog.open(log);
      WriteAheadLog wal = WriteAheadLog.open(new FailsOnSync(log));
      BufferPool pool = BufferPool.create(pager, wal, 1);
      replace(pool, number, 11);

      assertThrows(StorageException.class, pool::commit);
      assertThrows(StorageException.class, pool::rollback);
      assertThrows(StorageException.class, () -> read(pool, number));
      assertEquals(10, pager.readPage(number).payload().getInt());

      // This disk retains the bytes already written, so recovery sees the commit marker.
      BufferPool reopened = BufferPool.create(Pager.open(database), WriteAheadLog.open(log), 1);
      assertEquals(11, read(reopened, number));
    }
  }

  private static void replace(BufferPool pool, long pageNumber, int value) {
    try (PageRef ref = pool.pin(pageNumber)) {
      ref.replace(page(value));
    }
  }

  private static int read(BufferPool pool, long pageNumber) {
    try (PageRef ref = pool.pin(pageNumber)) {
      return ref.page().payload().getInt();
    }
  }

  private static Page page(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value).flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }

  /** Allows writes to reach the test disk before failing at the sync boundary. */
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
      throw new IOException("Injected WAL sync failure");
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }
}
