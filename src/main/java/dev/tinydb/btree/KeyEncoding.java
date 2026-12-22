package dev.tinydb.btree;

import static java.nio.ByteOrder.BIG_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.tinydb.common.CorruptionException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.Arrays;

/** Encodes B+ tree keys in unsigned lexicographic sort order. */
public final class KeyEncoding {

  private static final int ZERO = 0x00;
  private static final int ESCAPED_ZERO = 0xFF;

  private KeyEncoding() {}

  /** Encodes a signed 64-bit integer in eight bytes that sort in numeric order. */
  public static byte[] encodeLong(long value) {
    return ByteBuffer.allocate(Long.BYTES)
        .order(BIG_ENDIAN)
        .putLong(value ^ Long.MIN_VALUE)
        .array();
  }

  /** Reads one integer component and advances past its eight bytes. */
  public static long decodeLong(ByteBuffer input) {
    if (input.remaining() < Long.BYTES) {
      throw new CorruptionException("Truncated integer key component");
    }

    // Use the file format's byte order regardless of the caller's buffer settings.
    ByteBuffer cursor = input.duplicate().order(BIG_ENDIAN);
    long value = cursor.getLong() ^ Long.MIN_VALUE;
    input.position(cursor.position());
    return value;
  }

  /** Encodes one text component as escaped, terminated UTF-8. */
  public static byte[] encodeText(String value) {
    ByteBuffer utf8;
    try {
      utf8 = UTF_8.newEncoder().encode(CharBuffer.wrap(value));
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("Text key contains malformed Unicode", e);
    }

    ByteArrayOutputStream encoded = new ByteArrayOutputStream(); // Dynamically growing byte array
    while (utf8.hasRemaining()) {
      int next = Byte.toUnsignedInt(utf8.get());
      encoded.write(next);
      if (next == ZERO) {
        encoded.write(ESCAPED_ZERO); // to distinguish zero from terminnator
      }
    }

    encoded.write(ZERO);
    encoded.write(ZERO);
    return encoded.toByteArray();
  }

  /** Reads one text component and advances past its terminator. */
  public static String decodeText(ByteBuffer input) {
    ByteBuffer cursor = input.duplicate();
    ByteArrayOutputStream utf8 = new ByteArrayOutputStream();

    while (cursor.hasRemaining()) {
      int next = Byte.toUnsignedInt(cursor.get());
      if (next != ZERO) {
        utf8.write(next);
        continue;
      }

      if (!cursor.hasRemaining()) {
        throw new CorruptionException("Truncated text key escape or terminator");
      }

      int marker = Byte.toUnsignedInt(cursor.get());
      if (marker == ZERO) {
        String value = decodeUtf8(utf8.toByteArray());

        // Publish the new position only after the entire component is valid.
        input.position(cursor.position());
        return value;
      }
      if (marker != ESCAPED_ZERO) {
        throw new CorruptionException("Invalid text key escape");
      }
      utf8.write(ZERO);
    }

    throw new CorruptionException("Missing text key terminator");
  }

  /** Joins an encoded indexed value and an encoded primary key. */
  public static byte[] encodeComposite(byte[] indexedValue, byte[] primaryKey) {
    int length = Math.addExact(indexedValue.length, primaryKey.length);
    byte[] result = Arrays.copyOf(indexedValue, length);
    System.arraycopy(primaryKey, 0, result, indexedValue.length, primaryKey.length);
    return result;
  }

  /** Compares two encoded keys byte by byte, treating each byte as unsigned. */
  public static int compare(byte[] left, byte[] right) {
    return Arrays.compareUnsigned(left, right);
  }

  private static String decodeUtf8(byte[] bytes) {
    try {
      return UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      throw new CorruptionException("Text key contains invalid UTF-8");
    }
  }
}
