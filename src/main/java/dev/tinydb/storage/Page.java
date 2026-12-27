package dev.tinydb.storage;

import static java.nio.ByteOrder.BIG_ENDIAN;

import dev.tinydb.common.CorruptionException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.zip.CRC32C;

/** An immutable image of a v1 TinyDB page. */
public final class Page {

  public static final int SIZE_BYTES = 4_096;
  public static final int PAYLOAD_OFFSET = 8;
  public static final int PAYLOAD_BYTES = SIZE_BYTES - PAYLOAD_OFFSET;

  private static final int TYPE_OFFSET = 0;
  private static final int CHECKSUM_OFFSET = 4;

  private final PageType type;
  private final byte[] image;

  private Page(PageType type, byte[] ownedImage) {
    this.type = type;
    this.image = ownedImage;
  }

  /**
   * Copies the remaining payload bytes into a new page and zero-fills the rest. The source buffer's
   * position is preserved.
   */
  public static Page create(PageType type, ByteBuffer contents) {
    Objects.requireNonNull(type, "type");
    int length = contents.remaining();
    if (length > PAYLOAD_BYTES) {
      throw new IllegalArgumentException("Payload exceeds " + PAYLOAD_BYTES + " bytes");
    }

    byte[] image = new byte[SIZE_BYTES];
    image[TYPE_OFFSET] = (byte) type.id();
    contents.duplicate().get(image, PAYLOAD_OFFSET, length);

    ByteBuffer.wrap(image).order(BIG_ENDIAN).putInt(CHECKSUM_OFFSET, checksum(image));
    return new Page(type, image);
  }

  /** Decodes exactly one page and rejects an invalid checksum, prefix, or type. */
  public static Page decode(byte[] encoded) {
    if (encoded.length != SIZE_BYTES) {
      throw new CorruptionException(
          "Expected " + SIZE_BYTES + " page bytes, got " + encoded.length);
    }

    byte[] image = encoded.clone();
    int storedChecksum = ByteBuffer.wrap(image).order(BIG_ENDIAN).getInt(CHECKSUM_OFFSET);
    if (storedChecksum != checksum(image)) {
      throw new CorruptionException("Page CRC32C mismatch");
    }

    for (int offset = TYPE_OFFSET + 1; offset < CHECKSUM_OFFSET; offset++) {
      if (image[offset] != 0) {
        throw new CorruptionException("Nonzero reserved page-prefix byte at offset " + offset);
      }
    }

    return new Page(PageType.fromId(Byte.toUnsignedInt(image[TYPE_OFFSET])), image);
  }

  /** Returns the page's decoded type. */
  public PageType type() {
    return type;
  }

  /** Returns an independent read-only cursor starting at payload byte zero. */
  public ByteBuffer payload() {
    return ByteBuffer.wrap(image, PAYLOAD_OFFSET, PAYLOAD_BYTES)
        .slice()
        .asReadOnlyBuffer()
        .order(BIG_ENDIAN);
  }

  /** Returns a detached copy of all 4096 on-disk bytes. */
  public byte[] encode() {
    return image.clone();
  }

  private static int checksum(byte[] image) {
    CRC32C crc = new CRC32C();
    crc.update(image, 0, CHECKSUM_OFFSET);

    // Feed four zero bytes in place of the stored checksum.
    for (int i = 0; i < Integer.BYTES; i++) {
      crc.update(0);
    }

    crc.update(image, PAYLOAD_OFFSET, PAYLOAD_BYTES);

    // CRC32C is an unsigned 32-bit value. The cast preserves its 32 bits.
    return (int) crc.getValue();
  }
}
