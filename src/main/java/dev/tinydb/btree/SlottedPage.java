package dev.tinydb.btree;

import static java.nio.ByteOrder.BIG_ENDIAN;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Objects;

/** Mutable editor for a B+ tree page payload. */
public final class SlottedPage {

  private static final int PAYLOAD_BYTES = Page.PAYLOAD_BYTES;
  private static final int COUNT_OFFSET = 0;
  private static final int CELL_START_OFFSET = 2;
  private static final int RIGHT_LINK_OFFSET = 4;
  private static final int HEADER_BYTES = 12;
  static final int SLOT_BYTES = Short.BYTES;
  static final int CELL_HEADER_BYTES = 2 * Short.BYTES;

  private final PageType type;
  private final Config config;
  private ByteBuffer data;

  private SlottedPage(PageType type, Config config) {
    this.type = type;
    this.config = Objects.requireNonNull(config, "config");
    this.data = ByteBuffer.allocate(PAYLOAD_BYTES).order(BIG_ENDIAN);
  }

  /** Creates an empty leaf or internal page. */
  public static SlottedPage empty(PageType type, Config config) {
    if (!isTreePage(type)) {
      throw new IllegalArgumentException("Expected a B+ tree page type");
    }

    SlottedPage page = new SlottedPage(type, config);
    putU16(page.data, CELL_START_OFFSET, PAYLOAD_BYTES);
    return page;
  }

  /** Copies and validates the payload of an already checksummed page. */
  public static SlottedPage decode(Page image, Config config) {
    if (!isTreePage(image.type())) {
      throw new CorruptionException("Expected a B+ tree page, got " + image.type());
    }

    SlottedPage page = new SlottedPage(image.type(), config);
    page.data.put(image.payload()).clear();
    page.validateLayout();
    return page;
  }

  /** Returns an immutable snapshot with a fresh page checksum. */
  public Page toPage() {
    return Page.create(type, data);
  }

  /** Returns the number of live cells. */
  public int size() {
    return u16(data, COUNT_OFFSET);
  }

  /** Returns the leaf sibling or internal rightmost child field. */
  public long rightLink() {
    return data.getLong(RIGHT_LINK_OFFSET);
  }

  /** Sets the right link. Zero represents an absent link at this layer. */
  public void setRightLink(long pageNumber) {
    if (pageNumber < 0) {
      throw new IllegalArgumentException("Right link cannot be negative");
    }
    data.putLong(RIGHT_LINK_OFFSET, pageNumber);
  }

  /** Returns a detached copy of the key at the given sorted slot index. */
  public byte[] keyAt(int index) {
    int offset = cellOffset(index);
    int start = offset + CELL_HEADER_BYTES;
    return Arrays.copyOfRange(data.array(), start, start + u16(data, offset));
  }

  /** Returns a detached copy of the value at the given sorted slot index. */
  public byte[] valueAt(int index) {
    int offset = cellOffset(index);
    int start = offset + CELL_HEADER_BYTES + u16(data, offset);
    int length = u16(data, offset + Short.BYTES);
    return Arrays.copyOfRange(data.array(), start, start + length);
  }

  /** Returns the matching slot or {@code -(insertionPoint + 1)} if the key is absent. */
  public int search(byte[] key) {
    Objects.requireNonNull(key, "key");
    int low = 0;
    int high = size();

    while (low < high) {
      int middle = (low + high) >>> 1;
      int comparison = KeyEncoding.compare(keyAt(middle), key);
      if (comparison < 0) {
        low = middle + 1;
      } else if (comparison > 0) {
        high = middle;
      } else {
        return middle;
      }
    }

    return -(low + 1);
  }

  public boolean tryInsert(byte[] key, byte[] value) {
    return insert(key, value, config.maxKeyBytes(), config.maxCellBytes());
  }

  boolean tryInsertFormatCell(byte[] key, byte[] value) {
    return insert(
        key, value, Config.MAX_V1_CELL_BYTES - CELL_HEADER_BYTES, Config.MAX_V1_CELL_BYTES);
  }

  private boolean insert(byte[] key, byte[] value, int maxKeyBytes, int maxCellBytes) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");

    long total = (long) CELL_HEADER_BYTES + key.length + value.length;
    if (key.length == 0 || key.length > maxKeyBytes || total > maxCellBytes) {
      throw new IllegalArgumentException("Key or cell violates the configured size limits");
    }
    int cellBytes = (int) total;

    int found = search(key);
    if (found >= 0) {
      throw new IllegalArgumentException("Duplicate key");
    }
    int index = -found - 1;
    int count = size();
    int nextDirectoryEnd = slotOffset(count + 1);

    if (nextDirectoryEnd + cellBytes > contentStart()) {
      if (nextDirectoryEnd + cellBytes + liveCellBytes() > PAYLOAD_BYTES) {
        return false;
      }
      compact();
    }

    int offset = contentStart() - cellBytes;
    putU16(data, offset, key.length);
    putU16(data, offset + Short.BYTES, value.length);
    System.arraycopy(key, 0, data.array(), offset + CELL_HEADER_BYTES, key.length);
    System.arraycopy(value, 0, data.array(), offset + CELL_HEADER_BYTES + key.length, value.length);

    // Arraycopy handles overlapping ranges when moving the directory entries.
    System.arraycopy(
        data.array(),
        slotOffset(index),
        data.array(),
        slotOffset(index + 1),
        (count - index) * SLOT_BYTES);
    putU16(data, slotOffset(index), offset);
    putU16(data, COUNT_OFFSET, count + 1);
    putU16(data, CELL_START_OFFSET, offset);
    return true;
  }

  /** Removes a cell from the directory. Its old bytes become reusable after compaction. */
  public void deleteAt(int index) {
    int count = size();
    Objects.checkIndex(index, count);
    System.arraycopy(
        data.array(),
        slotOffset(index + 1),
        data.array(),
        slotOffset(index),
        (count - index - 1) * SLOT_BYTES);
    putU16(data, slotOffset(count - 1), 0);
    putU16(data, COUNT_OFFSET, count - 1);

    if (count == 1) {
      putU16(data, CELL_START_OFFSET, PAYLOAD_BYTES);
    }
  }

  private void validateLayout() {
    int count = size();
    int start = contentStart();
    if (start < slotOffset(count) || start > PAYLOAD_BYTES) {
      throw new CorruptionException("Slot directory and cell area have invalid bounds");
    }
    if (rightLink() < 0) {
      throw new CorruptionException("Negative B+ tree right link");
    }

    BitSet occupied = new BitSet(PAYLOAD_BYTES);
    byte[] previousKey = null;

    for (int i = 0; i < count; i++) {
      int offset = cellOffset(i);

      // Prove the length fields fit before reading either one.
      if (offset < start || offset > PAYLOAD_BYTES - CELL_HEADER_BYTES) {
        throw new CorruptionException("Invalid cell offset in slot " + i);
      }

      int keyBytes = u16(data, offset);
      int wholeCell = cellLength(offset);
      if (keyBytes == 0
          || wholeCell > Config.MAX_V1_CELL_BYTES
          || wholeCell > PAYLOAD_BYTES - offset) {
        throw new CorruptionException("Invalid cell length in slot " + i);
      }

      int end = offset + wholeCell;
      int occupiedByte = occupied.nextSetBit(offset);
      if (occupiedByte >= 0 && occupiedByte < end) {
        throw new CorruptionException("Overlapping cells at slot " + i);
      }
      occupied.set(offset, end);

      byte[] key = keyAt(i);
      if (previousKey != null && KeyEncoding.compare(previousKey, key) >= 0) {
        throw new CorruptionException("Keys are out of order or duplicated at slot " + i);
      }
      previousKey = key;
    }
  }

  private int liveCellBytes() {
    int bytes = 0;
    for (int i = 0; i < size(); i++) {
      bytes += cellLength(cellOffset(i));
    }
    return bytes;
  }

  private void compact() {
    ByteBuffer packed = ByteBuffer.allocate(PAYLOAD_BYTES).order(BIG_ENDIAN);
    int count = size();
    int start = PAYLOAD_BYTES;

    // Copy only live cells and update their offsets in the new directory.
    for (int i = 0; i < count; i++) {
      int oldOffset = cellOffset(i);
      int length = cellLength(oldOffset);
      start -= length;
      System.arraycopy(data.array(), oldOffset, packed.array(), start, length);
      putU16(packed, slotOffset(i), start);
    }

    putU16(packed, COUNT_OFFSET, count);
    putU16(packed, CELL_START_OFFSET, start);
    packed.putLong(RIGHT_LINK_OFFSET, rightLink());
    data = packed;
  }

  private int contentStart() {
    return u16(data, CELL_START_OFFSET);
  }

  private int cellOffset(int index) {
    Objects.checkIndex(index, size());
    return u16(data, slotOffset(index));
  }

  private int cellLength(int offset) {
    return CELL_HEADER_BYTES + u16(data, offset) + u16(data, offset + Short.BYTES);
  }

  private static int slotOffset(int index) {
    return HEADER_BYTES + index * SLOT_BYTES;
  }

  private static boolean isTreePage(PageType type) {
    return type == PageType.BTREE_LEAF || type == PageType.BTREE_INTERNAL;
  }

  private static int u16(ByteBuffer bytes, int offset) {
    return Short.toUnsignedInt(bytes.getShort(offset));
  }

  private static void putU16(ByteBuffer bytes, int offset, int value) {
    bytes.putShort(offset, (short) value);
  }

  /** Replaces a value without changing the cell's size or position. */
  void replaceValueAt(int index, byte[] value) {
    Objects.requireNonNull(value, "value");
    int offset = cellOffset(index);
    int oldLength = u16(data, offset + Short.BYTES);
    if (value.length != oldLength) {
      throw new IllegalArgumentException("Replacement value must keep the same length");
    }

    int valueStart = offset + CELL_HEADER_BYTES + u16(data, offset);
    System.arraycopy(value, 0, data.array(), valueStart, value.length);
  }
}
