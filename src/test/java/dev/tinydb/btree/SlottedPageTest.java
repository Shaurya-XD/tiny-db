package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.Config;
import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import java.nio.ByteBuffer;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class SlottedPageTest {

  private static final Config CONFIG = Config.defaults();

  @Test
  void roundTripsCellsInSortedOrderAndPreservesTheLink() {
    SlottedPage page = leaf();
    page.setRightLink(19);
    byte[] key = KeyEncoding.encodeLong(5);
    byte[] value = {42};

    assertTrue(page.tryInsert(key, value));
    assertTrue(page.tryInsert(KeyEncoding.encodeLong(-2), new byte[0]));
    assertTrue(insert(page, 2, 7));
    key[0] = 0;
    value[0] = 0;

    SlottedPage decoded = SlottedPage.decode(Page.decode(page.toPage().encode()), CONFIG);
    assertEquals(3, decoded.size());
    assertEquals(19L, decoded.rightLink());
    assertEquals(-2L, keyAt(decoded, 0));
    assertEquals(2L, keyAt(decoded, 1));
    assertEquals(5L, keyAt(decoded, 2));
    assertArrayEquals(new byte[0], decoded.valueAt(0));
    assertArrayEquals(new byte[] {42}, decoded.valueAt(2));
    assertEquals(1, decoded.search(KeyEncoding.encodeLong(2)));
    assertEquals(-3, decoded.search(KeyEncoding.encodeLong(3)));
  }

  @Test
  void deletingAMiddleSlotPreservesTheOtherCellsAndSnapshots() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    assertTrue(insert(page, 2, 22));
    assertTrue(insert(page, 3, 33));
    Page before = page.toPage();

    page.deleteAt(1);

    assertEquals(2, page.size());
    assertEquals(3L, keyAt(page, 1));
    assertArrayEquals(new byte[] {33}, page.valueAt(1));
    assertEquals(-2, page.search(KeyEncoding.encodeLong(2)));
    assertEquals(3, SlottedPage.decode(before, CONFIG).size());
    assertThrows(IndexOutOfBoundsException.class, () -> page.deleteAt(2));
  }

  @Test
  void compactsFragmentedSpaceBeforeReportingAPageFull() {
    SlottedPage page = leaf();
    page.setRightLink(31);

    // Eight key bytes plus four length bytes leave 948 bytes for the value.
    byte[] large = new byte[CONFIG.maxCellBytes() - Long.BYTES - 4];
    large[large.length - 1] = 77;

    for (long key = 1; key <= 4; key++) {
      assertTrue(page.tryInsert(KeyEncoding.encodeLong(key), large));
    }

    byte[] full = page.toPage().encode();
    assertFalse(page.tryInsert(KeyEncoding.encodeLong(5), large));
    assertArrayEquals(full, page.toPage().encode());

    page.deleteAt(1);
    assertTrue(page.tryInsert(KeyEncoding.encodeLong(5), large));

    SlottedPage decoded = SlottedPage.decode(page.toPage(), CONFIG);
    assertEquals(4, decoded.size());
    assertEquals(31L, decoded.rightLink());
    assertEquals(3L, keyAt(decoded, 1));
    assertEquals(5L, keyAt(decoded, 3));
    assertArrayEquals(large, decoded.valueAt(3));
  }

  @Test
  void rejectsInvalidInsertionsWithoutChangingThePage() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    byte[] before = page.toPage().encode();

    assertThrows(IllegalArgumentException.class, () -> insert(page, 1, 99));
    assertThrows(IllegalArgumentException.class, () -> page.tryInsert(new byte[0], new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> page.tryInsert(new byte[CONFIG.maxKeyBytes() + 1], new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> page.tryInsert(KeyEncoding.encodeLong(2), new byte[CONFIG.maxCellBytes()]));
    assertArrayEquals(before, page.toPage().encode());
  }

  @Test
  void rejectsDirectoryCountsAndContentStartsOutsideThePayload() {
    Page image = leaf().toPage();

    assertCorrupt(edit(image, data -> data.putShort(0, (short) 0xFFFF)));
    assertCorrupt(edit(image, data -> data.putShort(2, (short) 11)));
    assertCorrupt(edit(image, data -> data.putShort(2, (short) 4_089)));
  }

  @Test
  void rejectsSlotsPointingIntoTheDirectoryOrPastTheCellHeaderBoundary() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    Page image = page.toPage();

    assertCorrupt(edit(image, data -> data.putShort(12, (short) 12)));
    assertCorrupt(edit(image, data -> data.putShort(12, (short) 4_087)));
  }

  @Test
  void rejectsCellLengthsThatRunPastTheEndOrHaveAnEmptyKey() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    Page image = page.toPage();
    int cell = Short.toUnsignedInt(image.payload().getShort(12));

    assertCorrupt(edit(image, data -> data.putShort(cell, (short) 0)));
    assertCorrupt(edit(image, data -> data.putShort(cell + 2, (short) 100)));
    assertCorrupt(edit(image, data -> data.putShort(cell + 2, (short) 0xFFFF)));
  }

  @Test
  void rejectsTwoSlotsClaimingTheSameCell() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    assertTrue(insert(page, 2, 22));

    Page corrupt = edit(page.toPage(), data -> data.putShort(14, data.getShort(12)));

    CorruptionException error =
        assertThrows(CorruptionException.class, () -> SlottedPage.decode(corrupt, CONFIG));
    assertTrue(error.getMessage().contains("Overlapping"));
  }

  @Test
  void rejectsUnsortedSlotsEvenWhenTheCellsAreValid() {
    SlottedPage page = leaf();
    assertTrue(insert(page, 1, 11));
    assertTrue(insert(page, 2, 22));

    Page corrupt =
        edit(
            page.toPage(),
            data -> {
              short first = data.getShort(12);
              data.putShort(12, data.getShort(14));
              data.putShort(14, first);
            });

    assertCorrupt(corrupt);
  }

  @Test
  void validatesPageTypeAndRightLink() {
    SlottedPage internal = SlottedPage.empty(PageType.BTREE_INTERNAL, CONFIG);
    internal.setRightLink(8);

    assertEquals(8L, SlottedPage.decode(internal.toPage(), CONFIG).rightLink());
    assertThrows(IllegalArgumentException.class, () -> internal.setRightLink(-1));
    assertCorrupt(edit(internal.toPage(), data -> data.putLong(4, -1)));
    assertCorrupt(Page.create(PageType.FREE, ByteBuffer.allocate(0)));
  }

  private static SlottedPage leaf() {
    return SlottedPage.empty(PageType.BTREE_LEAF, CONFIG);
  }

  private static boolean insert(SlottedPage page, long key, int value) {
    return page.tryInsert(KeyEncoding.encodeLong(key), new byte[] {(byte) value});
  }

  private static long keyAt(SlottedPage page, int index) {
    return KeyEncoding.decodeLong(ByteBuffer.wrap(page.keyAt(index)));
  }

  private static Page edit(Page image, Consumer<ByteBuffer> change) {
    ByteBuffer payload = ByteBuffer.allocate(Page.PAYLOAD_BYTES);
    payload.put(image.payload()).clear();
    change.accept(payload);
    return Page.create(image.type(), payload);
  }

  private static void assertCorrupt(Page page) {
    assertThrows(CorruptionException.class, () -> SlottedPage.decode(page, CONFIG));
  }
}
