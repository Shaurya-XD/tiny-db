package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.PageType;
import org.junit.jupiter.api.Test;

class BTreeNodeTest {

  private static final Config CONFIG = Config.defaults();

  @Test
  void leafRoundTripsEntriesAndItsSibling() {
    LeafNode leaf = LeafNode.empty(CONFIG);
    assertEquals(0L, leaf.rightSibling());

    leaf.setRightSibling(9);
    assertTrue(leaf.tryInsert(key(20), new byte[] {7}));
    assertTrue(leaf.tryInsert(key(10), new byte[0]));

    LeafNode decoded = LeafNode.decode(leaf.toPage(), CONFIG);
    assertEquals(2, decoded.size());
    assertEquals(9L, decoded.rightSibling());
    assertArrayEquals(key(10), decoded.keyAt(0));
    assertArrayEquals(new byte[0], decoded.find(key(10)).orElseThrow());
    assertArrayEquals(new byte[] {7}, decoded.find(key(20)).orElseThrow());
    assertTrue(decoded.find(key(15)).isEmpty());
  }

  @Test
  void leafDeletionOnlyRemovesTheMatchingKey() {
    LeafNode leaf = LeafNode.empty(CONFIG);
    assertTrue(leaf.tryInsert(key(10), new byte[] {1}));
    assertTrue(leaf.tryInsert(key(20), new byte[] {2}));

    assertTrue(leaf.delete(key(10)));
    assertFalse(leaf.delete(key(10)));
    assertEquals(1, leaf.size());
    assertArrayEquals(key(20), leaf.keyAt(0));
    assertArrayEquals(new byte[] {2}, leaf.valueAt(0));
  }

  @Test
  void internalNodeRoutesEqualityRightAfterMiddleAndRightmostSplits() {
    InternalNode node = InternalNode.withOnlyChild(4, CONFIG);
    assertTrue(node.tryInsertSplit(key(20), 8)); // Children are 4, 8.
    assertTrue(node.tryInsertSplit(key(10), 6)); // Children are 4, 6, 8.
    assertTrue(node.tryInsertSplit(key(30), 9)); // Children are 4, 6, 8, 9.

    InternalNode decoded = InternalNode.decode(node.toPage(), CONFIG);
    assertEquals(3, decoded.separatorCount());
    assertArrayEquals(key(10), decoded.separatorAt(0));
    assertArrayEquals(key(20), decoded.separatorAt(1));
    assertEquals(4L, decoded.childFor(key(9)));
    assertEquals(6L, decoded.childFor(key(10)));
    assertEquals(6L, decoded.childFor(key(19)));
    assertEquals(8L, decoded.childFor(key(20)));
    assertEquals(9L, decoded.childFor(key(30)));
    assertEquals(9L, decoded.childFor(key(100)));
  }

  @Test
  void fullInternalNodeDoesNotChangeWhenItNeedsASplit() {
    InternalNode node = InternalNode.withOnlyChild(1, CONFIG);

    // A 256-byte key plus child pointer, lengths, and slot takes 270 bytes.
    for (int i = 1; i <= 15; i++) {
      assertTrue(node.tryInsertSplit(wideKey(i), i + 1L));
    }

    byte[] before = node.toPage().encode();
    assertFalse(node.tryInsertSplit(wideKey(16), 17));

    assertArrayEquals(before, node.toPage().encode());
    assertEquals(16L, node.childFor(wideKey(16)));
  }

  @Test
  void rejectsInvalidSplitArguments() {
    InternalNode node = InternalNode.withOnlyChild(4, CONFIG);
    assertThrows(IllegalArgumentException.class, () -> node.tryInsertSplit(key(10), 0));
    assertThrows(IllegalArgumentException.class, () -> node.tryInsertSplit(key(10), 4));

    assertTrue(node.tryInsertSplit(key(10), 6));
    assertThrows(IllegalArgumentException.class, () -> node.tryInsertSplit(key(10), 8));
    assertEquals(1, node.separatorCount());
  }

  @Test
  void rejectsBadChildPointersEvenWhenSlottedLayoutIsValid() {
    SlottedPage missingRightmost = SlottedPage.empty(PageType.BTREE_INTERNAL, CONFIG);
    assertThrows(
        CorruptionException.class, () -> InternalNode.decode(missingRightmost.toPage(), CONFIG));

    SlottedPage shortPointer = SlottedPage.empty(PageType.BTREE_INTERNAL, CONFIG);
    shortPointer.setRightLink(8);
    assertTrue(shortPointer.tryInsert(key(20), new byte[] {4}));
    assertThrows(
        CorruptionException.class, () -> InternalNode.decode(shortPointer.toPage(), CONFIG));

    SlottedPage zeroPointer = SlottedPage.empty(PageType.BTREE_INTERNAL, CONFIG);
    zeroPointer.setRightLink(8);
    assertTrue(zeroPointer.tryInsert(key(20), new byte[Long.BYTES]));
    assertThrows(
        CorruptionException.class, () -> InternalNode.decode(zeroPointer.toPage(), CONFIG));
  }

  @Test
  void rejectsReadingALeafAsABranchOrABranchAsALeaf() {
    LeafNode leaf = LeafNode.empty(CONFIG);
    InternalNode branch = InternalNode.withOnlyChild(4, CONFIG);

    assertThrows(CorruptionException.class, () -> InternalNode.decode(leaf.toPage(), CONFIG));
    assertThrows(CorruptionException.class, () -> LeafNode.decode(branch.toPage(), CONFIG));
  }

  private static byte[] key(long value) {
    return KeyEncoding.encodeLong(value);
  }

  private static byte[] wideKey(int value) {
    // The 254 ASCII bytes plus the terminator fill the default 256-byte key limit.
    return KeyEncoding.encodeText("x".repeat(253) + (char) ('A' + value));
  }
}
