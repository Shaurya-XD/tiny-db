package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.DatabaseBusyException;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import dev.tinydb.wal.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DatabaseStorageTest {

  private static final Config CONFIG = Config.defaults();

  @TempDir Path tempDir;

  @Test
  void replaysTheWalBeforeReadingADamagedDatabaseHeader() throws IOException {
    Path path = tempDir.resolve("recovery.db");
    long number = initialize(path);

    try (FileIO database = FileChannelIO.open(path);
        FileIO log = FileChannelIO.open(walPath(path))) {
      Pager pager = Pager.open(database);
      WriteAheadLog wal = WriteAheadLog.open(log);
      wal.commit(Map.of(0L, pager.header().toPage(), number, page(11)), pager.header().pageCount());

      // Damage the physical header after saving a valid image in the WAL.
      database.writeFully(0, ByteBuffer.wrap(new byte[] {0}));
      database.sync();
    }

    try (DatabaseStorage storage = DatabaseStorage.open(path, CONFIG)) {
      assertEquals(11, read(storage, number));
    }

    try (FileIO database = FileChannelIO.open(path);
        FileIO log = FileChannelIO.open(walPath(path))) {
      assertEquals(11, Pager.open(database).readPage(number).payload().getInt());
      assertEquals(0L, WriteAheadLog.open(log).committedPageCount());
    }
  }

  @Test
  void rejectsASecondOpenAndAllowsReopeningAfterClose() throws IOException {
    Path path = tempDir.resolve("locked.db");

    try (DatabaseStorage first = DatabaseStorage.open(path, CONFIG)) {
      first.commit();
      assertThrows(DatabaseBusyException.class, () -> DatabaseStorage.open(path, CONFIG));
    }

    try (DatabaseStorage reopened = DatabaseStorage.open(path, CONFIG)) {
      reopened.commit();
    }
  }

  @Test
  void checkpointRequiresClosedPinsAndASettledWriteSet() throws IOException {
    Path path = tempDir.resolve("checkpoint.db");
    long number = initialize(path);

    try (DatabaseStorage storage = DatabaseStorage.open(path, CONFIG)) {
      try (PageRef ref = storage.pin(number)) {
        ref.replace(page(11));
        assertThrows(IllegalStateException.class, storage::checkpoint);
      }

      assertThrows(IllegalStateException.class, storage::checkpoint);
      storage.commit();
      storage.checkpoint();
      assertEquals(11, read(storage, number));
    }

    try (FileIO database = FileChannelIO.open(path);
        FileIO log = FileChannelIO.open(walPath(path))) {
      assertEquals(11, Pager.open(database).readPage(number).payload().getInt());
      assertTrue(WriteAheadLog.open(log).readCommittedPage(number).isEmpty());
    }
  }

  @Test
  void failedOpenReleasesTheDatabaseLock() throws IOException {
    Path path = tempDir.resolve("broken.db");
    try (FileIO file = FileChannelIO.open(path)) {
      file.writeFully(0, ByteBuffer.wrap(new byte[] {0}));
    }

    assertThrows(CorruptionException.class, () -> DatabaseStorage.open(path, CONFIG));

    // Repair the fixture and try again. The first open must have released its lock.
    try (FileIO file = FileChannelIO.open(path)) {
      file.truncate(0);
    }
    try (DatabaseStorage reopened = DatabaseStorage.open(path, CONFIG)) {
      reopened.checkpoint();
    }
  }

  @Test
  void closeLeavesCommittedChangesAvailableAndDiscardsPendingChanges() throws IOException {
    Path path = tempDir.resolve("close.db");
    long number = initialize(path);

    try (DatabaseStorage storage = DatabaseStorage.open(path, CONFIG)) {
      try (PageRef ref = storage.pin(number)) {
        ref.replace(page(11));
      }
      storage.commit();

      try (PageRef ref = storage.pin(number)) {
        ref.replace(page(99));
      }
    }

    try (DatabaseStorage reopened = DatabaseStorage.open(path, CONFIG)) {
      assertEquals(11, read(reopened, number));
    }
  }

  private static long initialize(Path path) throws IOException {
    try (FileIO file = FileChannelIO.open(path)) {
      Pager pager = Pager.open(file);
      long number = pager.allocatePage(page(10));
      pager.sync();
      return number;
    }
  }

  private static Path walPath(Path database) {
    return database.resolveSibling(database.getFileName() + ".wal");
  }

  private static int read(DatabaseStorage storage, long number) {
    try (PageRef ref = storage.pin(number)) {
      return ref.page().payload().getInt();
    }
  }

  private static Page page(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value).flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }
}
