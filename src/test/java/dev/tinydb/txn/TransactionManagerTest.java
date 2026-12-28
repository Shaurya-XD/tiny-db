package dev.tinydb.txn;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.DatabaseBusyException;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import dev.tinydb.storage.Pager;
import dev.tinydb.txn.TransactionManager.State;
import dev.tinydb.txn.TransactionManager.Transaction;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransactionManagerTest {

  private static final Config CONFIG = configWithShortLockTimeout();

  @TempDir Path tempDir;

  @Test
  void commitPublishesTheNewValueAndSurvivesReopen() throws IOException {
    Path path = tempDir.resolve("commit.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG)) {
      try (Transaction writer = manager.beginWrite()) {
        assertEquals(State.ACTIVE, writer.state());
        writer.replacePage(number, page(11));
        assertEquals(11, value(writer, number));

        writer.commit();

        assertEquals(State.COMMITTED, writer.state());
        assertThrows(IllegalStateException.class, () -> writer.readPage(number));
      }
      try (Transaction reader = manager.beginRead()) {
        assertEquals(11, value(reader, number));
        reader.commit();
        assertEquals(State.COMMITTED, reader.state());
      }
    }

    try (TransactionManager manager = TransactionManager.open(path, CONFIG);
        Transaction reader = manager.beginRead()) {
      assertEquals(11, value(reader, number));
    }
  }

  @Test
  void explicitRollbackAndCloseBothDiscardPendingWrites() throws IOException {
    Path path = tempDir.resolve("rollback.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG)) {
      try (Transaction writer = manager.beginWrite()) {
        writer.replacePage(number, page(11));
        writer.rollback();
        assertEquals(State.ROLLED_BACK, writer.state());
        assertThrows(IllegalStateException.class, writer::commit);
      }

      Transaction pending = manager.beginWrite();
      try (pending) {
        assertEquals(10, value(pending, number));
        pending.replacePage(number, page(12));
      }
      assertEquals(State.ROLLED_BACK, pending.state());

      try (Transaction reader = manager.beginRead()) {
        assertEquals(10, value(reader, number));
        assertThrows(IllegalStateException.class, () -> reader.replacePage(number, page(13)));
      }
    }
  }

  @Test
  void readersCanOverlapWhileAWriterTimesOut() throws Exception {
    Path path = tempDir.resolve("readers.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG);
        var executor = Executors.newSingleThreadExecutor()) {
      try (Transaction first = manager.beginRead()) {
        var second =
            executor.submit(
                () -> {
                  try (Transaction reader = manager.beginRead()) {
                    return value(reader, number);
                  }
                });

        assertEquals(10, second.get(5, TimeUnit.SECONDS).intValue());
        assertEquals(10, value(first, number));

        var writerTimeout =
            executor.submit(
                () -> {
                  assertThrows(DatabaseBusyException.class, manager::beginWrite);
                });
        writerTimeout.get(5, TimeUnit.SECONDS);
      }

      try (Transaction writer = manager.beginWrite()) {
        assertEquals(10, value(writer, number));
      }
    }
  }

  @Test
  void readerTimesOutWhileAWriterHoldsTheLock() throws Exception {
    Path path = tempDir.resolve("writer.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG);
        var executor = Executors.newSingleThreadExecutor()) {
      try (Transaction writer = manager.beginWrite()) {
        writer.replacePage(number, page(11));

        var readerTimeout =
            executor.submit(
                () -> {
                  assertThrows(DatabaseBusyException.class, manager::beginRead);
                });
        readerTimeout.get(5, TimeUnit.SECONDS);

        writer.commit();
      }

      var committedRead =
          executor.submit(
              () -> {
                try (Transaction reader = manager.beginRead()) {
                  return value(reader, number);
                }
              });
      assertEquals(11, committedRead.get(5, TimeUnit.SECONDS).intValue());
    }
  }

  @Test
  void rejectsNestedTransactionsAndCrossThreadUse() throws Exception {
    Path path = tempDir.resolve("owner.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG);
        var executor = Executors.newSingleThreadExecutor();
        Transaction reader = manager.beginRead()) {
      assertThrows(IllegalStateException.class, manager::beginRead);
      assertThrows(IllegalStateException.class, manager::beginWrite);
      assertThrows(IllegalStateException.class, manager::checkpoint);

      var wrongThread =
          executor.submit(
              () -> {
                assertThrows(IllegalStateException.class, () -> reader.readPage(number));
                assertThrows(IllegalStateException.class, reader::close);
              });
      wrongThread.get(5, TimeUnit.SECONDS);

      assertEquals(State.ACTIVE, reader.state());
      assertEquals(10, value(reader, number));
    }
  }

  @Test
  void keepsTheInterruptFlagWhenLockAcquisitionIsInterrupted() throws Exception {
    Path path = tempDir.resolve("interrupt.db");
    long number = initialize(path);

    try (TransactionManager manager = TransactionManager.open(path, CONFIG);
        var executor = Executors.newSingleThreadExecutor();
        Transaction writer = manager.beginWrite()) {
      var interrupted =
          executor.submit(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  assertThrows(DatabaseBusyException.class, manager::beginRead);
                  return Thread.currentThread().isInterrupted();
                } finally {
                  // Clear the flag before the worker returns to the executor.
                  Thread.interrupted();
                }
              });

      assertTrue(interrupted.get(5, TimeUnit.SECONDS));
      assertEquals(10, value(writer, number));
    }
  }

  private static int value(Transaction txn, long pageNumber) {
    return txn.readPage(pageNumber).payload().getInt();
  }

  private static long initialize(Path path) throws IOException {
    try (FileIO file = FileChannelIO.open(path)) {
      Pager pager = Pager.open(file);
      long pageNumber = pager.allocatePage(page(10));
      pager.sync();
      return pageNumber;
    }
  }

  private static Page page(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value).flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }

  private static Config configWithShortLockTimeout() {
    Config defaults = Config.defaults();
    return new Config(
        defaults.bufferPoolPages(),
        defaults.maxKeyBytes(),
        defaults.maxCellBytes(),
        defaults.walCheckpointFrames(),
        100,
        defaults.transactionIdleTimeoutMillis(),
        defaults.maxStatementBytes(),
        defaults.maxExpressionDepth(),
        defaults.maxIdentifierBytes(),
        defaults.maxSortRows(),
        defaults.maxConnections(),
        defaults.socketReadTimeoutMillis(),
        defaults.statementTimeoutMillis(),
        defaults.maxRequestBytes(),
        defaults.maxResultRows(),
        defaults.maxResultBytes(),
        defaults.synchronous());
  }
}
