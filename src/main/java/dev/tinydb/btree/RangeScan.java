package dev.tinydb.btree;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.LongFunction;

/** Iterates through a B+ tree's linked leaves in ascending key order. */
public final class RangeScan implements Iterator<BTree.Entry> {

  private final LongFunction<Page> readNode;
  private final Config config;
  private final byte[] upperExclusive;
  private final Set<Long> visited = new HashSet<>();

  private LeafNode leaf;
  private int index;
  private byte[] previousKey;
  private boolean finished;

  RangeScan(
      LongFunction<Page> readNode,
      Config config,
      long firstPageNumber,
      LeafNode firstLeaf,
      byte[] lowerInclusive,
      byte[] upperExclusive) {
    this.readNode = readNode;
    this.config = config;
    this.leaf = firstLeaf;
    this.upperExclusive = upperExclusive == null ? null : upperExclusive.clone();
    this.index = lowerInclusive == null ? 0 : insertionPoint(lowerInclusive);

    visited.add(firstPageNumber);
  }

  @Override
  public boolean hasNext() {
    if (finished) {
      return false;
    }

    // Advance through exhausted or empty leaves.
    while (index >= leaf.size()) {
      long nextPage = leaf.rightSibling();
      if (nextPage == 0) {
        finished = true;
        return false;
      }
      if (!visited.add(nextPage)) {
        throw new CorruptionException("Cycle in B+ tree leaf chain at page " + nextPage);
      }

      leaf = LeafNode.decode(readNode.apply(nextPage), config);
      index = 0;
    }

    byte[] key = leaf.keyAt(index);
    if (previousKey != null && KeyEncoding.compare(previousKey, key) >= 0) {
      throw new CorruptionException("B+ tree leaf chain is out of order");
    }
    if (upperExclusive != null && KeyEncoding.compare(key, upperExclusive) >= 0) {
      finished = true;
      return false;
    }

    return true;
  }

  @Override
  public BTree.Entry next() {
    if (!hasNext()) {
      throw new NoSuchElementException("Range scan is exhausted");
    }

    byte[] key = leaf.keyAt(index);
    byte[] value = leaf.valueAt(index);
    index++;

    // The returned key is mutable, so keep a separate copy for order validation.
    previousKey = key.clone();
    return new BTree.Entry(key, value);
  }

  private int insertionPoint(byte[] key) {
    int low = 0;
    int high = leaf.size();

    // Find the first slot whose key is greater than or equal to the lower bound.
    while (low < high) {
      int middle = (low + high) >>> 1;
      if (KeyEncoding.compare(leaf.keyAt(middle), key) < 0) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }

    return low;
  }
}
