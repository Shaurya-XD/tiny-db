package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileChannelIO;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.PageType;
import dev.tinydb.storage.Pager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BTreeTest {

  private static final Config CONFIG = Config.defaults();

  @TempDir Path tempDir;

  @Test
  void findsPresentKeysAndDistinguishesEmptyValuesFromMissingKeys() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = BTree.create(Pager.open(file), CONFIG);
      assertTrue(tree.find(key(4)).isEmpty());

      tree.insert(key(4), new byte[0]);
      tree.insert(key(-3), new byte[] {12});

      assertArrayEquals(new byte[0], tree.find(key(4)).orElseThrow());
      assertArrayEquals(new byte[] {12}, tree.find(key(-3)).orElseThrow());
      assertTrue(tree.find(key(5)).isEmpty());
    }
  }

  @Test
  void leafRootSplitKeepsTheRootNumberAndLinksTheNewLeaves() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();
      byte[] value = new byte[948];

      for (long i = 1; i <= 4; i++) {
        tree.insert(key(i), value);
      }
      assertEquals(PageType.BTREE_LEAF, pager.readPage(root).type());

      tree.insert(key(5), value);

      assertEquals(root, tree.rootPageNumber());
      InternalNode branch = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(1, branch.separatorCount());
      long leftNumber = branch.childAt(0);
      long rightNumber = branch.childAt(1);

      // The root is a parent now, and both leaf halves live on other pages.
      assertTrue(leftNumber != root && rightNumber != root && leftNumber != rightNumber);

      LeafNode left = LeafNode.decode(pager.readPage(leftNumber), CONFIG);
      LeafNode right = LeafNode.decode(pager.readPage(rightNumber), CONFIG);
      assertEquals(rightNumber, left.rightSibling());
      assertEquals(0L, right.rightSibling());
      assertArrayEquals(right.keyAt(0), branch.separatorAt(0));
      assertEquals(rightNumber, branch.childFor(branch.separatorAt(0)));

      for (long i = 1; i <= 5; i++) {
        assertArrayEquals(value, tree.find(key(i)).orElseThrow());
      }
    }
  }

  @Test
  void propagatesInternalSplitsAndFindsShuffledKeys() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();

      List<Integer> order = new ArrayList<>();
      for (int i = 0; i < 120; i++) {
        order.add(i);
      }
      Collections.shuffle(order, new Random(42));

      // Wide keys fill internal pages too, so this exercises root growth past two levels.
      for (int number : order) {
        tree.insert(wideKey(number), value(number));
      }

      assertEquals(root, tree.rootPageNumber());
      InternalNode branch = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(PageType.BTREE_INTERNAL, pager.readPage(branch.childAt(0)).type());

      for (int i = 0; i < 120; i++) {
        assertArrayEquals(value(i), tree.find(wideKey(i)).orElseThrow(), "key " + i);
      }
      assertTrue(tree.find(wideKey(120)).isEmpty());

      // Check sibling links across the splits as well as lookup through the branches.
      long leafPage = branch.childAt(0);
      while (pager.readPage(leafPage).type() == PageType.BTREE_INTERNAL) {
        leafPage = InternalNode.decode(pager.readPage(leafPage), CONFIG).childAt(0);
      }

      int expected = 0;
      long leavesVisited = 0;
      while (leafPage != 0) {
        assertTrue(++leavesVisited < pager.header().pageCount(), "leaf chain must terminate");
        LeafNode leaf = LeafNode.decode(pager.readPage(leafPage), CONFIG);
        for (int i = 0; i < leaf.size(); i++) {
          assertArrayEquals(wideKey(expected++), leaf.keyAt(i));
        }
        leafPage = leaf.rightSibling();
      }
      assertEquals(120, expected);
    }
  }

  @Test
  void reopensARealFileUsingTheOriginalRootNumber() throws IOException {
    Path path = tempDir.resolve("tree.tdb");
    long root;

    try (FileIO file = FileChannelIO.open(path)) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      root = tree.rootPageNumber();
      for (int i = 0; i < 20; i++) {
        tree.insert(wideKey(i), value(i));
      }
      pager.sync();
    }

    try (FileIO file = FileChannelIO.open(path)) {
      BTree tree = BTree.open(Pager.open(file), root, CONFIG);

      assertEquals(root, tree.rootPageNumber());
      for (int i = 0; i < 20; i++) {
        assertArrayEquals(value(i), tree.find(wideKey(i)).orElseThrow());
      }
    }
  }

  @Test
  void rejectsDuplicateAndOversizeCellsWithoutChangingTheTree() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      tree.insert(key(7), new byte[] {1});
      long pageCount = pager.header().pageCount();

      assertThrows(IllegalArgumentException.class, () -> tree.insert(key(7), new byte[] {2}));
      assertThrows(
          IllegalArgumentException.class,
          () -> tree.insert(key(8), new byte[CONFIG.maxCellBytes()]));

      assertEquals(pageCount, pager.header().pageCount());
      assertArrayEquals(new byte[] {1}, tree.find(key(7)).orElseThrow());
      assertTrue(tree.find(key(8)).isEmpty());
    }
  }

  @Test
  void rejectsCyclicAndOutOfRangeChildPointers() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();

      pager.writePage(root, InternalNode.withOnlyChild(root, CONFIG).toPage());
      assertThrows(CorruptionException.class, () -> tree.find(key(1)));

      long absent = pager.header().pageCount();
      pager.writePage(root, InternalNode.withOnlyChild(absent, CONFIG).toPage());
      assertThrows(CorruptionException.class, () -> tree.insert(key(1), new byte[0]));
    }
  }

  private static byte[] key(long number) {
    return KeyEncoding.encodeLong(number);
  }

  private static byte[] wideKey(int number) {
    return KeyEncoding.encodeText("x".repeat(248) + (10_000 + number));
  }

  private static byte[] value(int number) {
    byte[] value = new byte[680];
    ByteBuffer.wrap(value).putInt(number);
    return value;
  }
}
