package dev.tinydb.wal;

import static java.nio.ByteOrder.BIG_ENDIAN;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageType;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32C;

/** Binary layout for the WAL header and full-page frames. */
final class WalFormat {

  static final int HEADER_BYTES = 20;
  static final int FRAME_HEADER_BYTES = 28;
  static final int FRAME_BYTES = FRAME_HEADER_BYTES + Page.SIZE_BYTES;
  static final long MAX_DATABASE_PAGES = Long.MAX_VALUE / Page.SIZE_BYTES;

  private static final int MAGIC = 0x54445731; // ASCII "TDW1"
  private static final int HEADER_CHECKSUM_OFFSET = 16;
  private static final int FRAME_CHECKSUM_OFFSET = 24;

  private WalFormat() {}

  static byte[] encodeHeader(long salt) {
    byte[] bytes = new byte[HEADER_BYTES];
    ByteBuffer header = ByteBuffer.wrap(bytes).order(BIG_ENDIAN);
    header.putInt(MAGIC).putInt(Page.SIZE_BYTES).putLong(salt);
    header.putInt(HEADER_CHECKSUM_OFFSET, checksum(bytes, HEADER_CHECKSUM_OFFSET));
    return bytes;
  }

  static long decodeHeader(byte[] bytes) {
    ByteBuffer header = ByteBuffer.wrap(bytes).order(BIG_ENDIAN);
    if (header.getInt() != MAGIC || header.getInt() != Page.SIZE_BYTES) {
      throw new CorruptionException("Invalid WAL magic or page size");
    }

    long salt = header.getLong();
    if (header.getInt() != checksum(bytes, HEADER_CHECKSUM_OFFSET)) {
      throw new CorruptionException("WAL header checksum mismatch");
    }
    return salt;
  }

  static byte[] encodeFrame(long pageNumber, long commitPageCount, long salt, Page page) {
    byte[] bytes = new byte[FRAME_BYTES];
    ByteBuffer frame = ByteBuffer.wrap(bytes).order(BIG_ENDIAN);
    frame.putLong(pageNumber).putLong(commitPageCount).putLong(salt).putInt(0);
    frame.put(page.encode());
    frame.putInt(FRAME_CHECKSUM_OFFSET, checksum(bytes, FRAME_CHECKSUM_OFFSET));
    return bytes;
  }

  static Frame decodeFrame(byte[] bytes, long expectedSalt) {
    ByteBuffer frame = ByteBuffer.wrap(bytes).order(BIG_ENDIAN);
    long pageNumber = frame.getLong();
    long commitPageCount = frame.getLong();
    long salt = frame.getLong();
    int storedChecksum = frame.getInt();

    if (salt != expectedSalt || storedChecksum != checksum(bytes, FRAME_CHECKSUM_OFFSET)) {
      throw new CorruptionException("WAL frame has the wrong salt or checksum");
    }
    if (pageNumber < 0
        || pageNumber >= MAX_DATABASE_PAGES
        || commitPageCount < 0
        || commitPageCount > MAX_DATABASE_PAGES) {
      throw new CorruptionException("Invalid WAL frame page number or commit size");
    }

    Page page = Page.decode(Arrays.copyOfRange(bytes, FRAME_HEADER_BYTES, FRAME_BYTES));
    if (!hasExpectedPageType(pageNumber, page)) {
      throw new CorruptionException("WAL page type does not match its page number");
    }

    return new Frame(pageNumber, commitPageCount, page);
  }

  static boolean hasExpectedPageType(long pageNumber, Page page) {
    return (pageNumber == 0) == (page.type() == PageType.HEADER);
  }

  private static int checksum(byte[] bytes, int fieldOffset) {
    CRC32C crc = new CRC32C();
    crc.update(bytes, 0, fieldOffset);
    for (int i = 0; i < Integer.BYTES; i++) {
      crc.update(0);
    }

    int afterField = fieldOffset + Integer.BYTES;
    crc.update(bytes, afterField, bytes.length - afterField);
    return (int) crc.getValue();
  }

  record Frame(long pageNumber, long commitPageCount, Page page) {}
}
