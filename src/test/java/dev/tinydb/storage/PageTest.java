package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.CorruptionException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

class PageTest {

  @Test
  void roundTripsTheTypeAndRemainingPayloadBytes() {
    byte[] sourceBytes = {99, 10, 20, 99};
    ByteBuffer source = ByteBuffer.wrap(sourceBytes);
    source.position(1);
    source.limit(3);

    Page page = Page.create(PageType.BTREE_LEAF, source);
    assertEquals(1, source.position());
    sourceBytes[1] = 55;

    byte[] encoded = page.encode();
    assertEquals(4_096, encoded.length);
    assertEquals(3, Byte.toUnsignedInt(encoded[0]));
    assertArrayEquals(new byte[] {10, 20, 0}, new byte[] {encoded[8], encoded[9], encoded[10]});

    Page decoded = Page.decode(encoded);
    encoded[8] = 66;

    ByteBuffer payload = decoded.payload();
    assertEquals(PageType.BTREE_LEAF, decoded.type());
    assertTrue(payload.isReadOnly());
    assertEquals(10, Byte.toUnsignedInt(payload.get()));
    assertEquals(20, Byte.toUnsignedInt(payload.get()));
    assertEquals(0, decoded.payload().position());
  }

  @Test
  void storesCrc32cOfTheWholePageWithTheChecksumFieldZeroed() {
    byte[] image = Page.create(PageType.FREE, ByteBuffer.wrap(new byte[] {7})).encode();
    int storedChecksum = ByteBuffer.wrap(image).getInt(4);

    // Compute the expected value independently using an explicitly zeroed field.
    ByteBuffer.wrap(image).putInt(4, 0);
    CRC32C crc = new CRC32C();
    crc.update(image, 0, image.length);

    assertEquals(crc.getValue(), Integer.toUnsignedLong(storedChecksum));
  }

  @Test
  void detectsAFlippedPayloadBit() {
    byte[] image = Page.create(PageType.BTREE_LEAF, ByteBuffer.allocate(0)).encode();
    image[4_095] ^= 1;

    assertThrows(CorruptionException.class, () -> Page.decode(image));
  }

  @Test
  void rejectsAnUnknownPageTypeEvenWithAValidChecksum() {
    byte[] image = Page.create(PageType.FREE, ByteBuffer.allocate(0)).encode();
    image[0] = (byte) 255;
    refreshChecksum(image);

    assertThrows(CorruptionException.class, () -> Page.decode(image));
  }

  @Test
  void rejectsNonzeroReservedPrefixBytesEvenWithAValidChecksum() {
    byte[] image = Page.create(PageType.FREE, ByteBuffer.allocate(0)).encode();
    image[1] = 1;
    refreshChecksum(image);

    assertThrows(CorruptionException.class, () -> Page.decode(image));
  }

  @Test
  void rejectsInvalidPageAndPayloadLengths() {
    assertThrows(CorruptionException.class, () -> Page.decode(new byte[4_095]));
    assertThrows(CorruptionException.class, () -> Page.decode(new byte[4_097]));
    assertThrows(
        IllegalArgumentException.class,
        () -> Page.create(PageType.BTREE_LEAF, ByteBuffer.allocate(4_089)));
  }

  private static void refreshChecksum(byte[] image) {
    ByteBuffer bytes = ByteBuffer.wrap(image);
    bytes.putInt(4, 0);

    CRC32C crc = new CRC32C();
    crc.update(image, 0, image.length);
    bytes.putInt(4, (int) crc.getValue());
  }
}
