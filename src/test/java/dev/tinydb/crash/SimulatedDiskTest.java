package dev.tinydb.crash;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.tinydb.io.FileIO;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import org.junit.jupiter.api.Test;

class SimulatedDiskTest {

  @Test
  void overwritesAtAnOffsetAndRespectsBufferLimits() throws IOException {
    try (FileIO disk = new SimulatedDisk()) {
      disk.writeFully(0, ByteBuffer.wrap(new byte[] {1, 2, 3, 4}));

      ByteBuffer source = ByteBuffer.wrap(new byte[] {99, 8, 9, 99});
      source.position(1);
      source.limit(3);
      disk.writeFully(1, source);

      // Read two bytes into the middle of the destination buffer.
      ByteBuffer destination = ByteBuffer.wrap(new byte[] {99, 0, 0, 99});
      destination.position(1);
      destination.limit(3);
      disk.readFully(1, destination);

      assertEquals(3, source.position());
      assertEquals(3, destination.position());
      assertEquals(4L, disk.size());
      assertArrayEquals(new byte[] {99, 8, 9, 99}, destination.array());
    }
  }

  @Test
  void growsAndZeroFillsTheGap() throws IOException {
    try (FileIO disk = new SimulatedDisk()) {
      disk.writeFully(0, ByteBuffer.wrap(new byte[] {1}));
      disk.writeFully(3, ByteBuffer.wrap(new byte[] {4}));

      ByteBuffer destination = ByteBuffer.allocate(4);
      disk.readFully(0, destination);

      assertEquals(4L, disk.size());
      assertArrayEquals(new byte[] {1, 0, 0, 4}, destination.array());
    }
  }

  @Test
  void reportsEofAfterCopyingTheAvailableBytes() throws IOException {
    try (FileIO disk = new SimulatedDisk()) {
      disk.writeFully(0, ByteBuffer.wrap(new byte[] {10, 20, 30}));
      ByteBuffer destination = ByteBuffer.allocate(3);

      assertThrows(EOFException.class, () -> disk.readFully(1, destination));
      assertEquals(2, destination.position());
      assertArrayEquals(new byte[] {20, 30, 0}, destination.array());
    }
  }

  @Test
  void rejectsInvalidRangesBeforeChangingTheBufferOrDisk() throws IOException {
    try (FileIO disk = new SimulatedDisk()) {
      ByteBuffer buffer = ByteBuffer.allocate(1);

      assertThrows(IllegalArgumentException.class, () -> disk.readFully(-1, buffer));
      assertThrows(IllegalArgumentException.class, () -> disk.writeFully(Long.MAX_VALUE, buffer));
      assertThrows(IOException.class, () -> disk.writeFully(Integer.MAX_VALUE, buffer));

      assertEquals(0, buffer.position());
      assertEquals(0L, disk.size());
    }
  }

  @Test
  void emptyTransfersDoNotGrowTheDisk() throws IOException {
    try (FileIO disk = new SimulatedDisk()) {
      ByteBuffer empty = ByteBuffer.allocate(0);
      disk.writeFully(100, empty);
      disk.readFully(100, empty);

      assertEquals(0L, disk.size());
    }
  }

  @Test
  void syncRequiresAnOpenDisk() throws IOException {
    FileIO disk = new SimulatedDisk();
    try (disk) {
      disk.sync();
    }

    assertThrows(ClosedChannelException.class, disk::sync);
    assertThrows(ClosedChannelException.class, disk::size);
  }
}
