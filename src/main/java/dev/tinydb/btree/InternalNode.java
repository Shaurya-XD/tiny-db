package dev.tinydb.btree;

import static java.nio.ByteOrder.BIG_ENDIAN;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import java.nio.ByteBuffer;
import java.util.Objects;

/** An editable B+ tree branch whose separators are lower bounds for their right subtrees. */
public final class InternalNode {

  private final SlottedPage slots;

  private InternalNode(SlottedPage slots) {
    this.slots = slots;
  }

  /** Creates a branch with one child and no separators yet. */
  public static InternalNode withOnlyChild(long childPage, Config config) {
    requireChildPage(childPage);
    SlottedPage slots = SlottedPage.empty(PageType.BTREE_INTERNAL, config);
    slots.setRightLink(childPage);
    return new InternalNode(slots);
  }

  /** Validates the slotted layout and every stored child pointer. */
  public static InternalNode decode(Page image, Config config) {
    if (image.type() != PageType.BTREE_INTERNAL) {
      throw new CorruptionException("Expected a B+ tree internal page");
    }

    InternalNode node = new InternalNode(SlottedPage.decode(image, config));
    for (int i = 0; i <= node.separatorCount(); i++) {
      node.childAt(i);
    }
    return node;
  }

  /** Returns an immutable, checksummed snapshot. */
  public Page toPage() {
    return slots.toPage();
  }

  public int separatorCount() {
    return slots.size();
  }

  public byte[] separatorAt(int index) {
    return slots.keyAt(index);
  }

  /** Returns child index 0 through separatorCount(), inclusive. */
  public long childAt(int index) {
    int count = separatorCount();
    Objects.checkIndex(index, count + 1);

    long pageNumber = index == count ? slots.rightLink() : decodeChild(slots.valueAt(index));
    if (pageNumber <= 0) {
      throw new CorruptionException("Invalid child page number at index " + index);
    }
    return pageNumber;
  }

  /** Chooses the child to search. An exact separator match goes right. */
  public long childFor(byte[] key) {
    return childAt(childIndexFor(key));
  }

  int childIndexFor(byte[] key) {
    int result = slots.search(key);
    return result >= 0 ? result + 1 : -result - 1;
  }

  /**
   * Records a child split. The existing page remains the left child, and newRightChild is the new
   * page to its right. Returns false if this branch needs a split.
   */
  public boolean tryInsertSplit(byte[] separator, long newRightChild) {
    requireChildPage(newRightChild);

    int result = slots.search(separator);
    if (result >= 0) {
      throw new IllegalArgumentException("Duplicate separator");
    }

    int index = -result - 1;
    long existingChild = childAt(index);
    if (existingChild == newRightChild) {
      throw new IllegalArgumentException("Split children must be different pages");
    }

    // Inserting the separator leaves the existing child on its left.
    if (!slots.tryInsert(separator, encodeChild(existingChild))) {
      return false;
    }

    // The next slot, or the right link, must now point to the new right child.
    int rightIndex = index + 1;
    if (rightIndex == separatorCount()) {
      slots.setRightLink(newRightChild);
    } else {
      slots.replaceValueAt(rightIndex, encodeChild(newRightChild));
    }
    return true;
  }

  /** Removes a child and its associated separator from a branch with at least two children. */
  void removeChildAt(int index) {
    int count = separatorCount();
    Objects.checkIndex(index, count + 1);
    if (count == 0) {
      throw new IllegalStateException("Removing the only child requires removing the branch");
    }

    if (index == 0) {
      slots.deleteAt(0);
      return;
    }

    // The separator just before the removed child stores the child we need to preserve.
    long survivingLeftChild = childAt(index - 1);
    slots.deleteAt(index - 1);

    if (index == count) {
      slots.setRightLink(survivingLeftChild);
    } else {
      slots.replaceValueAt(index - 1, encodeChild(survivingLeftChild));
    }
  }

  private static void requireChildPage(long pageNumber) {
    if (pageNumber <= 0) {
      throw new IllegalArgumentException("Child page number must be positive");
    }
  }

  static byte[] encodeChild(long pageNumber) {
    return ByteBuffer.allocate(Long.BYTES).order(BIG_ENDIAN).putLong(pageNumber).array();
  }

  private static long decodeChild(byte[] value) {
    if (value.length != Long.BYTES) {
      throw new CorruptionException("Internal cell must contain an eight-byte child pointer");
    }
    return ByteBuffer.wrap(value).order(BIG_ENDIAN).getLong();
  }
}
