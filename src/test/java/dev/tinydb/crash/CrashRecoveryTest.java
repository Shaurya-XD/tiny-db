package dev.tinydb.crash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.btree.BTree;
import dev.tinydb.btree.InternalNode;
import dev.tinydb.btree.KeyEncoding;
import dev.tinydb.btree.LeafNode;
import dev.tinydb.common.Config;
import dev.tinydb.crash.CrashDisk.Controller;
import dev.tinydb.crash.CrashDisk.Persistence;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.BufferPool;
import dev.tinydb.storage.PageRef;
import dev.tinydb.storage.Pager;
import dev.tinydb.wal.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class CrashRecoveryTest {

  private static final Config CONFIG = Config.defaults();
  private static final int ROUNDS = 4;
  private static final int CRASH_POINTS = ROUNDS * 10;
  private static final int RANDOM_TRIALS = 2_400;
  private static final long SUITE_SEED = 0x7D34A21BL;
  private static final int VALUE_BYTES = 948;

  @Test
  void crashAfterWriteLosesUnsyncedBytesAndInvalidatesTheOldHandle() throws IOException {
    Controller controller = new Controller(7, Persistence.DISCARD);
    CrashDisk disk = new CrashDisk(controller);

    try (FileIO old = disk.open()) {
      old.writeFully(0, ByteBuffer.wrap(new byte[] {10}));
      old.sync();
      controller.arm(1);

      assertThrows(
          SimulatedCrashException.class, () -> old.writeFully(0, ByteBuffer.wrap(new byte[] {20})));
      assertThrows(ClosedChannelException.class, old::size);
    }

    try (FileIO reopened = disk.open()) {
      assertEquals(10, readByte(reopened));
    }
  }

  @Test
  void crashAfterSyncRetainsBytesEvenThoughSyncDidNotReturn() throws IOException {
    Controller controller = new Controller(9, Persistence.DISCARD);
    CrashDisk disk = new CrashDisk(controller);

    try (FileIO old = disk.open()) {
      old.writeFully(0, ByteBuffer.wrap(new byte[] {20}));
      controller.arm(1);

      assertThrows(SimulatedCrashException.class, old::sync);
    }

    try (FileIO reopened = disk.open()) {
      assertEquals(20, readByte(reopened));
    }
  }

  @Test
  void recoversAtEveryCommitAndCheckpointBoundary() throws IOException {
    // The extra point confirms the expected operation count for this workload.
    runTrial(SUITE_SEED, Persistence.DISCARD, CRASH_POINTS + 1, false);

    for (Persistence mode : Persistence.values()) {
      for (int point = 1; point <= CRASH_POINTS; point++) {
        runTrial(SUITE_SEED, mode, point, true);
      }
    }
  }

  @Test
  void matchesAnAllowedTreeMapStateAcrossSeededCrashes() throws IOException {
    Random suite = new Random(SUITE_SEED);
    Persistence[] modes = Persistence.values();

    for (int trial = 0; trial < RANDOM_TRIALS; trial++) {
      long seed = suite.nextLong();
      Persistence mode = modes[suite.nextInt(modes.length)];
      int crashPoint = 1 + suite.nextInt(CRASH_POINTS);
      runTrial(seed, mode, crashPoint, true);
    }
  }

  @Test
  void recoversAgainAfterPowerLossDuringReplay() throws IOException {
    for (Persistence mode : Persistence.values()) {
      // Replay writes two database pages and syncs them. WAL reset then
      // truncates, syncs, writes a new header, and syncs again.
      for (int replayPoint = 1; replayPoint <= 7; replayPoint++) {
        runInterruptedReplay(mode, replayPoint);
      }
    }
  }

  private static void runInterruptedReplay(Persistence mode, int replayPoint) throws IOException {
    String context = "seed=" + SUITE_SEED + ", mode=" + mode + ", replayPoint=" + replayPoint;
    Controller controller = new Controller(SUITE_SEED, mode);
    CrashDisk database = new CrashDisk(controller);
    CrashDisk log = new CrashDisk(controller);
    TreeMap<Long, Integer> expected = new TreeMap<>();
    long root;

    try (FileIO databaseFile = database.open();
        FileIO logFile = log.open()) {
      Pager pager = Pager.open(databaseFile);
      BTree tree = BTree.create(pager, CONFIG);
      root = tree.rootPageNumber();

      for (long number = 0; number < 5; number++) {
        tree.insert(key(number), value((int) number));
        expected.put(number, (int) number);
      }
      pager.sync();

      InternalNode branch = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(1, branch.separatorCount(), context);

      WriteAheadLog wal = WriteAheadLog.open(logFile);
      BufferPool pool = BufferPool.create(pager, wal, 2);
      replaceValue(pool, branch.childAt(0), 0, 100);
      replaceValue(pool, branch.childAt(1), 4, 400);
      pool.commit();

      expected.put(0L, 100);
      expected.put(4L, 400);

      // The commit returned. Both changes must survive every subsequent crash.
      controller.arm(1);
      assertThrows(SimulatedCrashException.class, () -> wal.checkpoint(databaseFile), context);
    }

    try (FileIO databaseFile = database.open();
        FileIO logFile = log.open()) {
      WriteAheadLog recoveredLog = WriteAheadLog.open(logFile);
      controller.arm(replayPoint);

      assertThrows(
          SimulatedCrashException.class, () -> recoveredLog.checkpoint(databaseFile), context);
    }

    try (FileIO databaseFile = database.open();
        FileIO logFile = log.open()) {
      WriteAheadLog recoveredLog = WriteAheadLog.open(logFile);
      recoveredLog.checkpoint(databaseFile);

      BTree recovered = BTree.open(Pager.open(databaseFile), root, CONFIG);
      recovered.validateSingleTreeFile();

      assertEquals(expected, readTree(recovered), context);
      assertEquals(0L, recoveredLog.committedPageCount(), context);
    }
  }

  private static void runTrial(long seed, Persistence mode, int crashPoint, boolean expectCrash)
      throws IOException {
    String context = "seed=" + seed + ", mode=" + mode + ", crashPoint=" + crashPoint;
    Random workload = new Random(seed);
    Controller controller = new Controller(seed, mode);
    CrashDisk database = new CrashDisk(controller);
    CrashDisk log = new CrashDisk(controller);
    TreeMap<Long, Integer> acknowledged = new TreeMap<>();
    TreeMap<Long, Integer> candidate = null;
    boolean crashed = false;
    long root;

    try (FileIO databaseFile = database.open();
        FileIO logFile = log.open()) {
      Pager pager = Pager.open(databaseFile);
      BTree tree = BTree.create(pager, CONFIG);
      root = tree.rootPageNumber();

      // Five maximum-size entries split the root into two leaves.
      for (long number = 0; number < 5; number++) {
        tree.insert(key(number), value((int) number));
        acknowledged.put(number, (int) number);
      }
      tree.validateSingleTreeFile();

      InternalNode branch = InternalNode.decode(pager.readPage(root), CONFIG);
      long left = branch.childAt(0);
      long right = branch.childAt(1);
      assertEquals(1, branch.separatorCount(), context);
      assertEquals(3L, KeyEncoding.decodeLong(ByteBuffer.wrap(branch.separatorAt(0))), context);
      pager.sync();

      WriteAheadLog wal = WriteAheadLog.open(logFile);
      BufferPool pool = BufferPool.create(pager, wal, 2);
      controller.arm(crashPoint);

      try {
        for (int round = 0; round < ROUNDS; round++) {
          long leftKey = workload.nextInt(3);
          long rightKey = 3 + workload.nextInt(2);
          int leftValue = workload.nextInt();
          int rightValue = workload.nextInt();

          candidate = new TreeMap<>(acknowledged);
          candidate.put(leftKey, leftValue);
          candidate.put(rightKey, rightValue);

          replaceValue(pool, left, leftKey, leftValue);
          replaceValue(pool, right, rightKey, rightValue);
          pool.commit();

          // A returned commit is acknowledged and must survive this and later crashes.
          acknowledged = candidate;
          candidate = null;
          pool.assertNoPins();
          wal.checkpoint(databaseFile);
        }
      } catch (SimulatedCrashException e) {
        crashed = true;
      }
    }

    assertEquals(expectCrash, crashed, context);

    try (FileIO databaseFile = database.open();
        FileIO logFile = log.open()) {
      try {
        // Use the same ordering as DatabaseStorage.open().
        WriteAheadLog.open(logFile).checkpoint(databaseFile);
        BTree recovered = BTree.open(Pager.open(databaseFile), root, CONFIG);
        recovered.validateSingleTreeFile();

        TreeMap<Long, Integer> actual = readTree(recovered);
        assertTrue(
            actual.equals(acknowledged) || (candidate != null && actual.equals(candidate)),
            context
                + ", acknowledged="
                + acknowledged
                + ", interruptedCommit="
                + candidate
                + ", recovered="
                + actual);
      } catch (RuntimeException e) {
        throw new AssertionError("Recovery failed for " + context, e);
      }
    }
  }

  private static void replaceValue(BufferPool pool, long leafPage, long key, int value) {
    try (PageRef ref = pool.pin(leafPage)) {
      LeafNode leaf = LeafNode.decode(ref.page(), CONFIG);
      byte[] encodedKey = key(key);

      // A same-size replacement preserves leaf membership and separator bounds.
      assertTrue(leaf.delete(encodedKey));
      assertTrue(leaf.tryInsert(encodedKey, value(value)));
      ref.replace(leaf.toPage());
    }
  }

  private static TreeMap<Long, Integer> readTree(BTree tree) {
    TreeMap<Long, Integer> result = new TreeMap<>();
    tree.scan()
        .forEachRemaining(
            entry -> {
              long number = KeyEncoding.decodeLong(ByteBuffer.wrap(entry.key()));
              int value = ByteBuffer.wrap(entry.value()).getInt();
              result.put(number, value);
            });
    return result;
  }

  private static int readByte(FileIO file) throws IOException {
    ByteBuffer oneByte = ByteBuffer.allocate(1);
    file.readFully(0, oneByte);
    return Byte.toUnsignedInt(oneByte.get(0));
  }

  private static byte[] key(long number) {
    return KeyEncoding.encodeLong(number);
  }

  private static byte[] value(int number) {
    byte[] bytes = new byte[VALUE_BYTES];
    ByteBuffer.wrap(bytes).putInt(number);
    return bytes;
  }
}
