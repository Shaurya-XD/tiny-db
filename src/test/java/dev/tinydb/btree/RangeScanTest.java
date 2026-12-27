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
import dev.tinydb.storage.Pager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

class RangeScanTest {

  private static final Config CONFIG = Config.defaults();

  @Test
  void scansAcrossMultipleLeavesInSortedOrder() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = createTree(file);

      assertEquals(List.of(10L, 20L, 30L, 40L, 50L), keys(tree.scan()));
    }
  }

  @Test
  void includesLowerBoundAndExcludesUpperBound() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = createTree(file);

      assertEquals(List.of(20L, 30L), keys(tree.scan(key(20), key(40))));
      assertEquals(List.of(20L, 30L), keys(tree.scan(key(15), key(35))));
    }
  }

  @Test
  void supportsUnboundedAndEmptyRanges() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = createTree(file);

      assertEquals(List.of(10L, 20L), keys(tree.scan(null, key(30))));
      assertEquals(List.of(40L, 50L), keys(tree.scan(key(40), null)));
      assertTrue(keys(tree.scan(key(20), key(20))).isEmpty());
      assertTrue(keys(tree.scan(key(60), null)).isEmpty());
      assertThrows(IllegalArgumentException.class, () -> tree.scan(key(40), key(20)));
    }
  }

  @Test
  void handlesAnEmptyTreeAndExhaustedIterator() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = BTree.create(Pager.open(file), CONFIG);
      RangeScan scan = tree.scan();

      assertFalse(scan.hasNext());
      assertFalse(scan.hasNext());
      assertThrows(NoSuchElementException.class, scan::next);
    }
  }

  @Test
  void returnsDetachedEntriesAndCopiesTheUpperBound() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      BTree tree = createTree(file);
      byte[] upper = key(30);
      RangeScan scan = tree.scan(key(10), upper);

      // This would stop the scan immediately if it still referenced the caller's bound.
      upper[0] = 0;

      BTree.Entry first = scan.next();
      assertArrayEquals(key(10), first.key());

      // This would break order validation if the iterator retained the returned key.
      first.key()[0] = (byte) 0xFF;
      first.value()[0] = 99;

      assertEquals(List.of(20L), keys(scan));
      assertEquals(10, ByteBuffer.wrap(tree.find(key(10)).orElseThrow()).getInt());
    }
  }

  @Test
  void rejectsACycleInTheLeafChain() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      BTree tree = BTree.create(pager, CONFIG);
      tree.insert(key(10), new byte[] {10});

      long root = tree.rootPageNumber();
      LeafNode leaf = LeafNode.decode(pager.readPage(root), CONFIG);
      leaf.setRightSibling(root);
      pager.writePage(root, leaf.toPage());

      RangeScan scan = tree.scan();
      assertArrayEquals(key(10), scan.next().key());
      assertThrows(CorruptionException.class, scan::hasNext);
    }
  }

  private static BTree createTree(FileIO file) {
    BTree tree = BTree.create(Pager.open(file), CONFIG);

    // Large values force a leaf split with five entries.
    for (int number : new int[] {30, 10, 50, 20, 40}) {
      byte[] value = new byte[948];
      ByteBuffer.wrap(value).putInt(number);
      tree.insert(key(number), value);
    }

    return tree;
  }

  private static byte[] key(long value) {
    return KeyEncoding.encodeLong(value);
  }

  private static List<Long> keys(RangeScan scan) {
    List<Long> result = new ArrayList<>();
    while (scan.hasNext()) {
      result.add(KeyEncoding.decodeLong(ByteBuffer.wrap(scan.next().key())));
    }
    return result;
  }
}
