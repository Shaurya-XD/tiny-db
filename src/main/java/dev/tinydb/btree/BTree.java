package dev.tinydb.btree;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import dev.tinydb.storage.Pager;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** A page-backed B+ tree with a stable root page number. */
public final class BTree {

  private final Pager pager;
  private final Config config;
  private final long rootPage;

  private BTree(Pager pager, Config config, long rootPage) {
    this.pager = pager;
    this.config = config;
    this.rootPage = rootPage;
  }

  /** Allocates an empty root leaf. Save its page number to reopen the tree later. */
  public static BTree create(Pager pager, Config config) {
    Objects.requireNonNull(config, "config");
    long root = pager.allocatePage(LeafNode.empty(config).toPage());
    return new BTree(pager, config, root);
  }

  /** Opens the tree at a previously saved root page number. */
  public static BTree open(Pager pager, long rootPage, Config config) {
    Objects.requireNonNull(config, "config");
    BTree tree = new BTree(pager, config, rootPage);
    Page root = tree.readNode(rootPage);

    if (root.type() == PageType.BTREE_LEAF) {
      LeafNode.decode(root, config);
    } else {
      InternalNode.decode(root, config);
    }
    return tree;
  }

  public long rootPageNumber() {
    return rootPage;
  }

  /** Finds an exact encoded key. A present value can contain zero bytes. */
  public Optional<byte[]> find(byte[] key) {
    Objects.requireNonNull(key, "key");
    return descend(key).leaf().find(key);
  }

  /** Inserts a unique encoded key and propagates any splits to the root. */
  public void insert(byte[] key, byte[] value) {
    checkNewCell(key, value);
    Descent path = descend(key);
    LeafNode leaf = path.leaf();

    if (leaf.tryInsert(key, value)) {
      pager.writePage(path.pageNumber(), leaf.toPage());
      return;
    }

    Split split = splitLeaf(path.pageNumber(), leaf, key, value);

    // Walk the visited internal nodes from the leaf's parent back to the root.
    for (int i = path.branches().size() - 1; i >= 0 && split != null; i--) {
      split = insertIntoBranch(path.branches().get(i), split);
    }
  }

  /** Scans every key in ascending order. */
  public RangeScan scan() {
    return scan(null, null);
  }

  /**
   * Scans from lowerInclusive to upperExclusive. A null bound means that side of the range is
   * unbounded.
   */
  public RangeScan scan(byte[] lowerInclusive, byte[] upperExclusive) {
    if (lowerInclusive != null
        && upperExclusive != null
        && KeyEncoding.compare(lowerInclusive, upperExclusive) > 0) {
      throw new IllegalArgumentException("Lower bound exceeds upper bound");
    }

    // An empty key sorts before every valid, nonempty stored key.
    byte[] start = lowerInclusive == null ? new byte[0] : lowerInclusive.clone();
    Descent path = descend(start);

    return new RangeScan(
        this::readNode,
        config,
        path.pageNumber(),
        path.leaf(),
        lowerInclusive == null ? null : start,
        upperExclusive);
  }

  /** A detached key/value pair returned by a scan. */
  public record Entry(byte[] key, byte[] value) {

    public Entry {
      key = key.clone();
      value = value.clone();
    }

    @Override
    public byte[] key() {
      return key.clone();
    }

    @Override
    public byte[] value() {
      return value.clone();
    }
  }

  /** Deletes an exact encoded key and returns whether it existed. */
  public boolean delete(byte[] key) {
    Objects.requireNonNull(key, "key");
    Descent path = descend(key);
    LeafNode leaf = path.leaf();

    if (!leaf.delete(key)) {
      return false;
    }

    if (leaf.size() > 0 || path.pageNumber() == rootPage) {
      pager.writePage(path.pageNumber(), leaf.toPage());
      return true;
    }

    removeEmptyLeaf(path, key);
    return true;
  }

  private void removeEmptyLeaf(Descent path, byte[] key) {
    long nextLeaf = path.leaf().rightSibling();
    if (nextLeaf == path.pageNumber()) {
      throw new CorruptionException("Empty leaf points to itself");
    }
    if (nextLeaf != 0) {
      LeafNode.decode(readNode(nextLeaf), config);
    }

    // Find the predecessor while the search path still describes the original tree.
    long previousPage = previousLeafPage(path, key);

    List<Long> pagesToFree = new ArrayList<>();
    pagesToFree.add(path.pageNumber());

    // If the entire path disappears, retain the original root as an empty leaf.
    long replacementPage = rootPage;
    Page replacement = LeafNode.empty(config).toPage();

    for (int i = path.branches().size() - 1; i >= 0; i--) {
      BranchStep step = path.branches().get(i);
      InternalNode branch = step.node();

      if (branch.separatorCount() > 0) {
        branch.removeChildAt(branch.childIndexFor(key));
        replacementPage = step.pageNumber();
        replacement = branch.toPage();
        break;
      }

      if (step.pageNumber() != rootPage) {
        pagesToFree.add(step.pageNumber());
      }
    }

    if (previousPage != 0) {
      LeafNode previous = LeafNode.decode(readNode(previousPage), config);
      if (previous.rightSibling() != path.pageNumber() || previousPage == nextLeaf) {
        throw new CorruptionException("Broken leaf chain before page " + path.pageNumber());
      }
      previous.setRightSibling(nextLeaf);
      pager.writePage(previousPage, previous.toPage());
    }

    // Remove the parent reference before allowing the allocator to reuse any page.
    pager.writePage(replacementPage, replacement);
    for (long pageNumber : pagesToFree) {
      pager.freePage(pageNumber);
    }
  }

  /** Finds the previous leaf using the existing search path. Zero means leftmost. */
  private long previousLeafPage(Descent path, byte[] key) {
    Set<Long> visited = new HashSet<>();
    visited.add(path.pageNumber());
    for (BranchStep step : path.branches()) {
      visited.add(step.pageNumber());
    }

    // Find the first ancestor where the search had a child to its left.
    for (int i = path.branches().size() - 1; i >= 0; i--) {
      InternalNode branch = path.branches().get(i).node();
      int childIndex = branch.childIndexFor(key);
      if (childIndex == 0) {
        continue;
      }

      // The last leaf in that left subtree is the predecessor.
      long pageNumber = branch.childAt(childIndex - 1);
      while (visited.add(pageNumber)) {
        Page page = readNode(pageNumber);
        if (page.type() == PageType.BTREE_LEAF) {
          return pageNumber;
        }
        InternalNode node = InternalNode.decode(page, config);
        pageNumber = node.childAt(node.separatorCount());
      }

      throw new CorruptionException("Cycle or shared page while finding leaf predecessor");
    }

    return 0;
  }

  /** Validates the tree rooted here and the pager's free list. */
  public void validate() {
    validatePages();
  }

  /** Also verifies that every non-header page belongs to this tree or the free list. */
  public void validateSingleTreeFile() {
    long accountedFor = validatePages();
    long expected = pager.header().pageCount() - 1;
    if (accountedFor != expected) {
      throw new CorruptionException(
          "Database has unaccounted pages: expected "
              + expected
              + ", accounted for "
              + accountedFor);
    }
  }

  private long validatePages() {
    Set<Long> seen = new HashSet<>();
    ArrayDeque<ValidationFrame> pending = new ArrayDeque<>();
    pending.push(new ValidationFrame(rootPage, 0, null, null));

    int leafDepth = -1;
    long expectedLeaf = 0;

    while (!pending.isEmpty()) {
      ValidationFrame frame = pending.pop();
      long pageNumber = frame.pageNumber();
      if (!seen.add(pageNumber)) {
        throw new CorruptionException("B+ tree page is reachable more than once: " + pageNumber);
      }

      Page page = readNode(pageNumber);
      if (page.type() == PageType.BTREE_INTERNAL) {
        InternalNode node = InternalNode.decode(page, config);
        pushChildren(pending, frame, node);
        continue;
      }

      LeafNode leaf = LeafNode.decode(page, config);
      if (leafDepth == -1) {
        leafDepth = frame.depth();
      } else {
        if (frame.depth() != leafDepth) {
          throw new CorruptionException("B+ tree leaves have different depths");
        }
        if (expectedLeaf != pageNumber) {
          throw new CorruptionException(
              "Leaf sibling link disagrees with tree order at " + pageNumber);
        }
      }

      if (leaf.size() == 0) {
        if (pageNumber != rootPage) {
          throw new CorruptionException("Empty non-root leaf at page " + pageNumber);
        }
      } else {
        // Decoding checked local key order, so only the endpoints need bound checks.
        if ((frame.lower() != null && KeyEncoding.compare(leaf.keyAt(0), frame.lower()) < 0)
            || (frame.upper() != null
                && KeyEncoding.compare(leaf.keyAt(leaf.size() - 1), frame.upper()) >= 0)) {
          throw new CorruptionException(
              "Leaf key is outside its separator bounds at " + pageNumber);
        }
      }

      expectedLeaf = leaf.rightSibling();
    }

    if (expectedLeaf != 0) {
      throw new CorruptionException("Last leaf must end the sibling chain");
    }

    // One set catches free-list cycles and pages shared by the tree and free list.
    long freePage = pager.header().freeListHead();
    while (freePage != 0) {
      if (!seen.add(freePage)) {
        throw new CorruptionException("Repeated page in the tree or free list: " + freePage);
      }
      freePage = pager.freeSuccessor(freePage);
    }

    return seen.size();
  }

  private static void pushChildren(
      ArrayDeque<ValidationFrame> pending, ValidationFrame frame, InternalNode node) {
    byte[] upper = frame.upper();

    // Push right to left so the stack visits leaves from left to right.
    for (int i = node.separatorCount(); i >= 0; i--) {
      byte[] lower = i == 0 ? frame.lower() : node.separatorAt(i - 1);
      if (i > 0
          && ((frame.lower() != null && KeyEncoding.compare(lower, frame.lower()) <= 0)
              || (frame.upper() != null && KeyEncoding.compare(lower, frame.upper()) >= 0))) {
        throw new CorruptionException(
            "Internal separator is outside its inherited bounds at " + frame.pageNumber());
      }

      pending.push(new ValidationFrame(node.childAt(i), frame.depth() + 1, lower, upper));
      upper = lower;
    }
  }

  private record ValidationFrame(long pageNumber, int depth, byte[] lower, byte[] upper) {}

  private Descent descend(byte[] key) {
    List<BranchStep> branches = new ArrayList<>();
    Set<Long> visited = new HashSet<>();
    long number = rootPage;

    while (visited.add(number)) {
      Page page = readNode(number);
      if (page.type() == PageType.BTREE_LEAF) {
        return new Descent(number, LeafNode.decode(page, config), branches);
      }

      InternalNode branch = InternalNode.decode(page, config);
      long child = branch.childFor(key);
      branches.add(new BranchStep(number, branch, child));
      number = child;
    }

    throw new CorruptionException("Cycle in B+ tree descent at page " + number);
  }

  private Page readNode(long pageNumber) {
    if (pageNumber <= 0 || pageNumber >= pager.header().pageCount()) {
      throw new CorruptionException("B+ tree page number outside the database: " + pageNumber);
    }

    Page page = pager.readPage(pageNumber);
    if (page.type() != PageType.BTREE_LEAF && page.type() != PageType.BTREE_INTERNAL) {
      throw new CorruptionException("B+ tree points to a non-node page: " + pageNumber);
    }
    return page;
  }

  private Split splitLeaf(long pageNumber, LeafNode leaf, byte[] key, byte[] value) {
    List<LeafCell> cells = new ArrayList<>(leaf.size() + 1);
    int index = 0;
    while (index < leaf.size() && KeyEncoding.compare(leaf.keyAt(index), key) < 0) {
      cells.add(new LeafCell(leaf.keyAt(index), leaf.valueAt(index)));
      index++;
    }
    cells.add(new LeafCell(key, value));
    for (; index < leaf.size(); index++) {
      cells.add(new LeafCell(leaf.keyAt(index), leaf.valueAt(index)));
    }

    int[] widths = new int[cells.size()];
    for (int i = 0; i < cells.size(); i++) {
      LeafCell cell = cells.get(i);
      widths[i] = storedWidth(cell.key().length, cell.value().length);
    }

    int boundary = splitBoundary(widths);
    byte[] separator = cells.get(boundary).key();
    if (separator.length > Config.MAX_V1_CELL_BYTES - SlottedPage.CELL_HEADER_BYTES - Long.BYTES) {
      throw new CorruptionException("Leaf separator is too large for an internal cell");
    }

    SlottedPage left = buildLeaf(cells.subList(0, boundary));
    SlottedPage right = buildLeaf(cells.subList(boundary, cells.size()));

    // Splice the new leaf between the left half and the old right sibling.
    right.setRightLink(leaf.rightSibling());
    long rightNumber = pager.allocatePage(right.toPage());
    left.setRightLink(rightNumber);
    return publishSplit(pageNumber, left.toPage(), separator, rightNumber);
  }

  private SlottedPage buildLeaf(List<LeafCell> cells) {
    SlottedPage leaf = SlottedPage.empty(PageType.BTREE_LEAF, config);
    for (LeafCell cell : cells) {
      if (!leaf.tryInsertFormatCell(cell.key(), cell.value())) {
        throw new IllegalStateException("Split leaf does not fit on one page");
      }
    }
    return leaf;
  }

  private Split insertIntoBranch(BranchStep step, Split split) {
    InternalNode oldNode = step.node();
    int count = oldNode.separatorCount();
    List<byte[]> keys = new ArrayList<>(count + 1);
    List<Long> children = new ArrayList<>(count + 2);
    int insertAt = 0;

    for (int i = 0; i < count; i++) {
      byte[] existing = oldNode.separatorAt(i);
      int order = KeyEncoding.compare(existing, split.separator());
      if (order == 0) {
        throw new CorruptionException("Split produced a duplicate internal separator");
      }
      if (order < 0) {
        insertAt++;
      }
      keys.add(existing);
      children.add(oldNode.childAt(i));
    }
    children.add(oldNode.childAt(count));

    if (children.get(insertAt) != step.childPage()) {
      throw new CorruptionException("Split separator does not route to the original child");
    }
    keys.add(insertAt, split.separator());
    children.add(insertAt + 1, split.rightPage());

    Optional<Page> combined = buildBranch(keys, children, 0, keys.size());
    if (combined.isPresent()) {
      pager.writePage(step.pageNumber(), combined.orElseThrow());
      return null;
    }

    int[] widths = new int[keys.size()];
    for (int i = 0; i < keys.size(); i++) {
      widths[i] = storedWidth(keys.get(i).length, Long.BYTES);
    }

    // The promoted separator belongs to the parent and is omitted from both halves.
    int promoteAt = splitBoundary(widths);
    Page left = buildBranch(keys, children, 0, promoteAt).orElseThrow();
    Page right = buildBranch(keys, children, promoteAt + 1, keys.size()).orElseThrow();
    long rightNumber = pager.allocatePage(right);
    return publishSplit(step.pageNumber(), left, keys.get(promoteAt), rightNumber);
  }

  /** Builds separators in [from, to), with children in [from, to]. */
  private Optional<Page> buildBranch(List<byte[]> keys, List<Long> children, int from, int to) {
    SlottedPage branch = SlottedPage.empty(PageType.BTREE_INTERNAL, config);
    branch.setRightLink(children.get(to));
    for (int i = from; i < to; i++) {
      if (!branch.tryInsertFormatCell(keys.get(i), InternalNode.encodeChild(children.get(i)))) {
        return Optional.empty();
      }
    }
    return Optional.of(branch.toPage());
  }

  private Split publishSplit(long original, Page left, byte[] separator, long rightNumber) {
    if (original != rootPage) {
      pager.writePage(original, left);
      return new Split(separator, rightNumber);
    }

    // Neither child keeps the old root number. That page becomes their parent.
    long leftNumber = pager.allocatePage(left);
    Page replacement =
        buildBranch(List.of(separator), List.of(leftNumber, rightNumber), 0, 1).orElseThrow();
    pager.writePage(rootPage, replacement);
    return null;
  }

  private void checkNewCell(byte[] key, byte[] value) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");

    // A leaf key may later become a separator with an eight-byte child pointer.
    long cellBytes = (long) SlottedPage.CELL_HEADER_BYTES + key.length;
    if (key.length == 0
        || key.length > config.maxKeyBytes()
        || cellBytes + value.length > config.maxCellBytes()
        || cellBytes + Long.BYTES > config.maxCellBytes()) {
      throw new IllegalArgumentException("Key or value exceeds the B+ tree cell limits");
    }
  }

  private static int storedWidth(int keyBytes, int valueBytes) {
    return SlottedPage.SLOT_BYTES + SlottedPage.CELL_HEADER_BYTES + keyBytes + valueBytes;
  }

  /** Returns the first index after the prefix containing at least half the live bytes. */
  private static int splitBoundary(int[] widths) {
    int total = 0;
    for (int width : widths) {
      total += width;
    }

    int left = 0;
    int index = 0;
    while (left * 2 < total) {
      left += widths[index++];
    }
    return index;
  }

  private record Descent(long pageNumber, LeafNode leaf, List<BranchStep> branches) {}

  private record BranchStep(long pageNumber, InternalNode node, long childPage) {}

  private record LeafCell(byte[] key, byte[] value) {}

  private record Split(byte[] separator, long rightPage) {}
}
