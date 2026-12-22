package dev.tinydb.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tinydb.common.CorruptionException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Test;

class KeyEncodingTest {

  @Test
  void writesTheSignFlippedIntegerInBigEndianOrder() {
    byte[] expected = {(byte) 0x80, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07};
    byte[] encoded = KeyEncoding.encodeLong(0x0001_0203_0405_0607L);

    assertArrayEquals(expected, encoded);

    // The caller's byte order must not affect decoding.
    ByteBuffer input = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
    assertEquals(0x0001_0203_0405_0607L, KeyEncoding.decodeLong(input));
    assertEquals(Long.BYTES, input.position());
    assertEquals(ByteOrder.LITTLE_ENDIAN, input.order());
  }

  @Test
  void roundTripsAndSortsSignedIntegerBoundaries() {
    long[] ordered = {Long.MIN_VALUE, -256, -1, 0, 1, 255, 256, Long.MAX_VALUE};

    for (int i = 0; i < ordered.length; i++) {
      byte[] current = KeyEncoding.encodeLong(ordered[i]);
      assertEquals(ordered[i], KeyEncoding.decodeLong(ByteBuffer.wrap(current)));

      if (i > 0) {
        byte[] previous = KeyEncoding.encodeLong(ordered[i - 1]);
        assertTrue(KeyEncoding.compare(previous, current) < 0);
      }
    }
  }

  @Test
  void matchesSignedOrderingForSeededIntegerPairs() {
    long seed = 27_141L;
    Random random = new Random(seed);

    for (int i = 0; i < 2_000; i++) {
      long left = random.nextLong();
      long right = random.nextLong();
      int comparison =
          KeyEncoding.compare(KeyEncoding.encodeLong(left), KeyEncoding.encodeLong(right));

      assertEquals(
          Integer.signum(Long.compare(left, right)),
          Integer.signum(comparison),
          "seed=" + seed + ", pair=" + i);
    }
  }

  @Test
  void escapesZeroAndRoundTripsText() {
    assertArrayEquals(
        new byte[] {0x41, 0x00, (byte) 0xFF, 0x42, 0x00, 0x00}, KeyEncoding.encodeText("A\0B"));

    for (String value : new String[] {"", "A\0B", "caf\u00E9", "\uD83D\uDE00"}) {
      ByteBuffer input = ByteBuffer.wrap(KeyEncoding.encodeText(value));
      assertEquals(value, KeyEncoding.decodeText(input));
      assertFalse(input.hasRemaining());
    }
  }

  @Test
  void sortsTextPrefixesAndUnicodeInUtf8Order() {
    // U+E000 sorts before U+10000 in UTF-8 order.
    String[] ordered = {"", "\0", "\u0001", "a", "a\0", "aa", "\uE000", "\uD800\uDC00"};

    for (int i = 1; i < ordered.length; i++) {
      byte[] previous = KeyEncoding.encodeText(ordered[i - 1]);
      byte[] current = KeyEncoding.encodeText(ordered[i]);
      assertTrue(KeyEncoding.compare(previous, current) < 0);
    }
  }

  @Test
  void decodesCompositeComponentsAndSortsByPrimaryKeyOnATie() {
    byte[] indexed = KeyEncoding.encodeText("a\0");
    byte[] lower = KeyEncoding.encodeComposite(indexed, KeyEncoding.encodeLong(-2));
    byte[] higher = KeyEncoding.encodeComposite(indexed, KeyEncoding.encodeLong(5));
    byte[] other =
        KeyEncoding.encodeComposite(KeyEncoding.encodeText("aa"), KeyEncoding.encodeLong(-100));

    assertTrue(KeyEncoding.compare(lower, higher) < 0);
    assertTrue(KeyEncoding.compare(higher, other) < 0);
    assertEquals(0, KeyEncoding.compare(lower, lower.clone()));

    ByteBuffer input = ByteBuffer.wrap(lower);
    assertEquals("a\0", KeyEncoding.decodeText(input));
    assertEquals(indexed.length, input.position());
    assertEquals(-2L, KeyEncoding.decodeLong(input));
    assertFalse(input.hasRemaining());
  }

  @Test
  void rejectsTruncatedIntegersWithoutConsumingInput() {
    ByteBuffer input = ByteBuffer.allocate(Long.BYTES);
    input.position(1);

    assertThrows(CorruptionException.class, () -> KeyEncoding.decodeLong(input));
    assertEquals(1, input.position());
  }

  @Test
  void rejectsMalformedTextWithoutConsumingInput() {
    byte[][] invalid = {
      {0x41}, // Missing terminator
      {0x41, 0x00}, // Truncated escape or terminator
      {0x00, 0x01}, // Unknown escape marker
      {(byte) 0xC0, (byte) 0x80, 0, 0} // Invalid UTF-8 with a valid terminator
    };

    for (byte[] bytes : invalid) {
      ByteBuffer input = ByteBuffer.wrap(bytes);
      assertThrows(CorruptionException.class, () -> KeyEncoding.decodeText(input));
      assertEquals(0, input.position());
    }
  }

  @Test
  void rejectsAnUnpairedSurrogateWhenEncodingText() {
    assertThrows(IllegalArgumentException.class, () -> KeyEncoding.encodeText("\uD800"));
  }
}
