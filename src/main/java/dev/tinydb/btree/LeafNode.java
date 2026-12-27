package dev.tinydb.btree;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import java.util.Optional;

/** An editable B+ tree leaf with sorted key/value cells. */
public final class LeafNode {

  private final SlottedPage slots;

  private LeafNode(SlottedPage slots) {
    this.slots = slots;
  }

  /** Creates an empty leaf with no right sibling. */
  public static LeafNode empty(Config config) {
    return new LeafNode(SlottedPage.empty(PageType.BTREE_LEAF, config));
  }

  /** Validates and copies a leaf page before editing it. */
  public static LeafNode decode(Page image, Config config) {
    if (image.type() != PageType.BTREE_LEAF) {
      throw new CorruptionException("Expected a B+ tree leaf page");
    }
    return new LeafNode(SlottedPage.decode(image, config));
  }

  /** Returns an immutable, checksummed snapshot. */
  public Page toPage() {
    return slots.toPage();
  }

  public int size() {
    return slots.size();
  }

  public byte[] keyAt(int index) {
    return slots.keyAt(index);
  }

  public byte[] valueAt(int index) {
    return slots.valueAt(index);
  }

  /** Returns the next leaf page number, or zero at the end of the chain. */
  public long rightSibling() {
    return slots.rightLink();
  }

  public void setRightSibling(long pageNumber) {
    slots.setRightLink(pageNumber);
  }

  /** Finds an exact key. A present value can contain zero bytes. */
  public Optional<byte[]> find(byte[] key) {
    int index = slots.search(key);
    return index < 0 ? Optional.empty() : Optional.of(slots.valueAt(index));
  }

  /** Inserts a unique key, returning false if the leaf needs a split. */
  public boolean tryInsert(byte[] key, byte[] value) {
    return slots.tryInsert(key, value);
  }

  /** Deletes the key from this leaf and returns whether it existed. */
  public boolean delete(byte[] key) {
    int index = slots.search(key);
    if (index < 0) {
      return false;
    }

    slots.deleteAt(index);
    return true;
  }
}
