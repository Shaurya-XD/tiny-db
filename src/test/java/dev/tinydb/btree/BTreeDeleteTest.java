package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileIO;
import dev.tinydb.storage.PageType;
import dev.tinydb.storage.Pager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BTreeDeleteTest {

  private static final Config CONFIG = Config.defaults();

  @Test
  void deletesFromRootLeafAndReportsMissingKeys() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();
      tree.insert(key(10), new byte[0]);

      assertFalse(tree.delete(key(9)));
      assertTrue(tree.delete(key(10)));
      assertFalse(tree.delete(key(10)));

      assertTrue(tree.find(key(10)).isEmpty());
      assertFalse(tree.scan().hasNext());
      assertEquals(root, tree.rootPageNumber());
      assertEquals(PageType.BTREE_LEAF, pager.readPage(root).type());
      assertEquals(0L, pager.header().freeListHead());
    }
  }

  @Test
  void keepsANonemptyLeafAndItsLowerBound() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithLargeValues(pager, 5);
      long root = tree.rootPageNumber();
      InternalNode before = InternalNode.decode(pager.readPage(root), CONFIG);
      byte[] oldSeparator = before.separatorAt(0);
      long rightLeaf = before.childAt(1);

      assertArrayEquals(key(4), oldSeparator);
      assertTrue(tree.delete(key(4)));

      InternalNode after = InternalNode.decode(pager.readPage(root), CONFIG);
      assertArrayEquals(oldSeparator, after.separatorAt(0));
      assertEquals(rightLeaf, after.childAt(1));
      assertEquals(0L, pager.header().freeListHead());
      assertTrue(tree.find(key(4)).isEmpty());
      assertTrue(tree.find(key(5)).isPresent());

      tree.insert(key(4), new byte[] {42});
      assertArrayEquals(new byte[] {42}, tree.find(key(4)).orElseThrow());
    }
  }

  @Test
  void unlinksAnEmptyMiddleLeafAndReusesItsPageOnASplit() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithLargeValues(pager, 8);
      long root = tree.rootPageNumber();
      long filePages = pager.header().pageCount();
      InternalNode before = InternalNode.decode(pager.readPage(root), CONFIG);

      assertEquals(2, before.separatorCount());
      long first = before.childAt(0);
      long middle = before.childAt(1);
      long last = before.childAt(2);

      for (long number = 4; number <= 6; number++) {
        assertTrue(tree.delete(key(number)));
      }

      InternalNode after = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(1, after.separatorCount());
      assertEquals(first, after.childAt(0));
      assertEquals(last, after.childAt(1));
      assertEquals(last, LeafNode.decode(pager.readPage(first), CONFIG).rightSibling());
      assertEquals(PageType.FREE, pager.readPage(middle).type());
      assertEquals(middle, pager.header().freeListHead());
      assertEquals(List.of(1L, 2L, 3L, 7L, 8L), scanKeys(tree));

      // The next rightmost split should allocate the freed page.
      for (long number = 9; number <= 11; number++) {
        tree.insert(key(number), new byte[948]);
      }

      assertEquals(PageType.BTREE_LEAF, pager.readPage(middle).type());
      assertEquals(filePages, pager.header().pageCount());
      assertEquals(0L, pager.header().freeListHead());
      assertEquals(List.of(1L, 2L, 3L, 7L, 8L, 9L, 10L, 11L), scanKeys(tree));
    }
  }

  @Test
  void removesTheLeftmostAndRightmostLeaves() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithLargeValues(pager, 8);
      long root = tree.rootPageNumber();
      InternalNode before = InternalNode.decode(pager.readPage(root), CONFIG);
      long left = before.childAt(0);
      long middle = before.childAt(1);
      long right = before.childAt(2);

      for (long number : new long[] {1, 2, 3, 7, 8}) {
        assertTrue(tree.delete(key(number)));
      }

      InternalNode after = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(0, after.separatorCount());
      assertEquals(middle, after.childAt(0));
      assertEquals(PageType.FREE, pager.readPage(left).type());
      assertEquals(PageType.FREE, pager.readPage(right).type());
      assertEquals(0L, LeafNode.decode(pager.readPage(middle), CONFIG).rightSibling());
      assertEquals(List.of(4L, 5L, 6L), scanKeys(tree));
    }
  }

  @Test
  void prunesEmptyBranchesAndRetainsTheRootWhenTheTreeEmpties() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      long root = tree.rootPageNumber();

      // Wide keys force internal splits as well as leaf splits.
      for (int number = 0; number < 100; number++) {
        tree.insert(wideKey(number), new byte[680]);
      }
      InternalNode top = InternalNode.decode(pager.readPage(root), CONFIG);
      assertEquals(PageType.BTREE_INTERNAL, pager.readPage(top.childAt(0)).type());

      for (int number = 0; number < 100; number++) {
        assertTrue(tree.delete(wideKey(number)), "key " + number);
      }

      assertEquals(root, tree.rootPageNumber());
      assertEquals(PageType.BTREE_LEAF, pager.readPage(root).type());
      assertFalse(tree.scan().hasNext());

      for (long page = 1; page < pager.header().pageCount(); page++) {
        if (page != root) {
          assertEquals(PageType.FREE, pager.readPage(page).type(), "page " + page);
        }
      }

      BTree reopened = BTree.open(Pager.open(file), root, CONFIG);
      assertFalse(reopened.scan().hasNext());
      reopened.insert(key(99), new byte[] {7});
      assertArrayEquals(new byte[] {7}, reopened.find(key(99)).orElseThrow());
    }
  }

  @Test
  void rejectsABrokenPredecessorLinkBeforeFreeingTheLeaf() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = treeWithLargeValues(pager, 5);
      assertTrue(tree.delete(key(5)));

      InternalNode root = InternalNode.decode(pager.readPage(tree.rootPageNumber()), CONFIG);
      long left = root.childAt(0);
      LeafNode predecessor = LeafNode.decode(pager.readPage(left), CONFIG);
      predecessor.setRightSibling(0);
      pager.writePage(left, predecessor.toPage());

      assertThrows(CorruptionException.class, () -> tree.delete(key(4)));
      assertTrue(tree.find(key(4)).isPresent());
      assertEquals(0L, pager.header().freeListHead());
    }
  }

  private static BTree treeWithLargeValues(Pager pager, int count) {
    BTree tree = BTree.create(pager, CONFIG);
    for (long number = 1; number <= count; number++) {
      tree.insert(key(number), new byte[948]);
    }
    return tree;
  }

  private static List<Long> scanKeys(BTree tree) {
    List<Long> result = new ArrayList<>();
    tree.scan()
        .forEachRemaining(
            entry -> result.add(KeyEncoding.decodeLong(ByteBuffer.wrap(entry.key()))));
    return result;
  }

  private static byte[] key(long number) {
    return KeyEncoding.encodeLong(number);
  }

  private static byte[] wideKey(int number) {
    return KeyEncoding.encodeText("x".repeat(248) + (10_000 + number));
  }
}
