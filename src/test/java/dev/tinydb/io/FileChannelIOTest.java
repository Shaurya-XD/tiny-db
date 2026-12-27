package dev.tinydb.io;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileChannelIOTest {

  @TempDir Path tempDir;

  @Test
  void writesAndReadsAfterReopening() throws IOException {
    Path path = tempDir.resolve("round-trip.tdb");
    byte[] bytes = {10, 20, 30};

    try (FileIO file = FileChannelIO.open(path)) {
      assertEquals(0L, file.size());
      file.writeFully(0, ByteBuffer.wrap(bytes));
      file.sync();
    }

    try (FileIO file = FileChannelIO.open(path)) {
      assertEquals(3L, file.size());

      ByteBuffer destination = ByteBuffer.allocate(3);
      file.readFully(0, destination);

      assertEquals(3, destination.position());
      assertArrayEquals(bytes, destination.array());
    }
  }

  @Test
  void overwritesAtOffsetUsingOnlyTheRemainingSourceBytes() throws IOException {
    try (FileIO file = FileChannelIO.open(tempDir.resolve("overwrite.tdb"))) {
      file.writeFully(0, ByteBuffer.wrap(new byte[] {1, 2, 3, 4}));

      ByteBuffer source = ByteBuffer.wrap(new byte[] {99, 8, 9, 99});
      // Only indices 1 and 2 are part of this transfer.
      source.position(1);
      source.limit(3);
      file.writeFully(1, source);

      assertEquals(3, source.position());
      assertEquals(4L, file.size());

      ByteBuffer destination = ByteBuffer.allocate(4);
      file.readFully(0, destination);
      assertArrayEquals(new byte[] {1, 8, 9, 4}, destination.array());
    }
  }

  @Test
  void reportsEofAfterAPartialRead() throws IOException {
    try (FileIO file = FileChannelIO.open(tempDir.resolve("short-file.tdb"))) {
      file.writeFully(0, ByteBuffer.wrap(new byte[] {7, 8}));
      ByteBuffer destination = ByteBuffer.allocate(3);

      assertThrows(EOFException.class, () -> file.readFully(0, destination));
      assertEquals(2, destination.position());
      assertEquals((byte) 7, destination.get(0));
      assertEquals((byte) 8, destination.get(1));
    }
  }

  @Test
  void rejectsNegativeOffsetsAndOverflowingRanges() throws IOException {
    try (FileIO file = FileChannelIO.open(tempDir.resolve("invalid-range.tdb"))) {
      ByteBuffer buffer = ByteBuffer.allocate(1);

      assertThrows(IllegalArgumentException.class, () -> file.readFully(-1, buffer));
      assertThrows(IllegalArgumentException.class, () -> file.writeFully(Long.MAX_VALUE, buffer));

      assertEquals(0, buffer.position());
      assertEquals(0L, file.size());
    }
  }

  @Test
  void emptyTransfersDoNotExtendTheFile() throws IOException {
    try (FileIO file = FileChannelIO.open(tempDir.resolve("empty-transfer.tdb"))) {
      ByteBuffer empty = ByteBuffer.allocate(0);
      file.writeFully(100, empty);
      file.readFully(100, empty);

      assertEquals(0L, file.size());
    }
  }

  @Test
  void tryWithResourcesClosesTheFile() throws IOException {
    FileIO file = FileChannelIO.open(tempDir.resolve("close.tdb"));
    try (file) {
      assertEquals(0L, file.size());
    }

    assertThrows(ClosedChannelException.class, () -> file.readFully(0, ByteBuffer.allocate(1)));
  }
}
