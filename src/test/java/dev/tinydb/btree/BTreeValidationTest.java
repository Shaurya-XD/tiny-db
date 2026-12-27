package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.Pager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class BTreeValidationTest {

  private static final Config CONFIG = Config.defaults();
  private static final long SEED = 0x71A2B3C4L;

  @Test
  void matchesTreeMapForOneHundredThousandRandomOperations() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = BTree.create(Pager.open(file), CONFIG);
      NavigableMap<byte[], byte[]> reference = new TreeMap<>(Arrays::compareUnsigned);
      Random random = new Random(SEED);
      long root = tree.rootPageNumber();

      for (int operation = 1; operation <= 100_000; operation++) {
        int number = random.nextInt(256) - 128;
        byte[] key = key(number);
        String context = "seed=" + SEED + ", operation=" + operation + ", key=" + number;

        switch (random.nextInt(4)) {
          case 0 -> {
            // Large values exercise splits with a modest number of distinct keys.
            byte[] value = new byte[680];
            ByteBuffer.wrap(value).putInt(random.nextInt());
            if (reference.containsKey(key)) {
              assertThrows(IllegalArgumentException.class, () -> tree.insert(key, value), context);
            } else {
              tree.insert(key, value);
              reference.put(key, value);
            }
          }
          case 1 -> assertEquals(reference.remove(key) != null, tree.delete(key), context);
          case 2 -> {
            byte[] expected = reference.get(key);
            if (expected == null) {
              assertTrue(tree.find(key).isEmpty(), context);
            } else {
              byte[] actual = tree.find(key).orElseThrow(() -> new AssertionError(context));
              assertArrayEquals(expected, actual, context);
            }
          }
          case 3 -> {
            byte[] end = key(number + random.nextInt(9));
            assertScan(tree.scan(key, end), reference.subMap(key, true, end, false), context);
          }
          default -> throw new AssertionError("Unexpected operation");
        }

        if (operation % 500 == 0) {
          assertDoesNotThrow(tree::validateSingleTreeFile, context);
          assertEquals(root, tree.rootPageNumber(), context);
          assertScan(tree.scan(), reference, context);
        }
      }
    }
  }

  @Test
  void rejectsASeparatorThatRoutesAStoredKeyToTheWrongRange() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithSplit(pager);
      long root = tree.rootPageNumber();
      InternalNode original = InternalNode.decode(pager.readPage(root), CONFIG);
      InternalNode corrupt = InternalNode.withOnlyChild(original.childAt(0), CONFIG);

      // The right leaf begins at 4, so a separator of 5 excludes a stored key.
      assertTrue(corrupt.tryInsertSplit(key(5), original.childAt(1)));
      pager.writePage(root, corrupt.toPage());

      assertThrows(CorruptionException.class, tree::validate);
    }
  }

  @Test
  void rejectsABrokenLeafChain() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithSplit(pager);
      InternalNode root = InternalNode.decode(pager.readPage(tree.rootPageNumber()), CONFIG);
      long leftPage = root.childAt(0);
      LeafNode left = LeafNode.decode(pager.readPage(leftPage), CONFIG);
      left.setRightSibling(0);
      pager.writePage(leftPage, left.toPage());

      assertThrows(CorruptionException.class, tree::validate);
    }
  }

  @Test
  void rejectsAChildPointerCycle() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();
      pager.writePage(root, InternalNode.withOnlyChild(root, CONFIG).toPage());

      assertThrows(CorruptionException.class, tree::validate);
    }
  }

  @Test
  void rejectsLeavesAtDifferentDepths() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithSplit(pager);
      long rootPage = tree.rootPageNumber();
      InternalNode root = InternalNode.decode(pager.readPage(rootPage), CONFIG);
      long wrapper =
          pager.allocatePage(InternalNode.withOnlyChild(root.childAt(1), CONFIG).toPage());
      InternalNode replacement = InternalNode.withOnlyChild(root.childAt(0), CONFIG);
      assertTrue(replacement.tryInsertSplit(root.separatorAt(0), wrapper));
      pager.writePage(rootPage, replacement.toPage());

      assertThrows(CorruptionException.class, tree::validate);
    }
  }

  @Test
  void singleTreeAccountingDetectsAnUnownedPage() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long extra = pager.allocatePage(LeafNode.empty(CONFIG).toPage());

      assertDoesNotThrow(tree::validate);
      assertThrows(CorruptionException.class, tree::validateSingleTreeFile);

      pager.freePage(extra);

      assertDoesNotThrow(tree::validateSingleTreeFile);
    }
  }

  private static void assertScan(RangeScan actual, Map<byte[], byte[]> expected, String context) {
    for (var entry : expected.entrySet()) {
      assertTrue(actual.hasNext(), context);
      BTree.Entry found = actual.next();
      assertArrayEquals(entry.getKey(), found.key(), context);
      assertArrayEquals(entry.getValue(), found.value(), context);
    }
    assertFalse(actual.hasNext(), context);
  }

  private static BTree treeWithSplit(Pager pager) {
    BTree tree = BTree.create(pager, CONFIG);
    for (int i = 1; i <= 5; i++) {
      tree.insert(key(i), new byte[948]);
    }
    return tree;
  }

  private static byte[] key(long number) {
    return KeyEncoding.encodeLong(number);
  }
}
