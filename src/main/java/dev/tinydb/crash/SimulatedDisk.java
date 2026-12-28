package dev.tinydb.crash;

import dev.tinydb.io.FileIO;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;

/** In-memory FileIO for single-threaded storage tests. */
public final class SimulatedDisk implements FileIO {

  private static final int MAX_FILE_BYTES = 64 * 1_024 * 1_024;

  private byte[] data = new byte[0];
  private boolean closed;

  @Override
  public void readFully(long offset, ByteBuffer destination) throws IOException {
    int requested = destination.remaining();
    checkTransfer(offset, requested);
    if (requested == 0) {
      return;
    }
    if (destination.isReadOnly()) {
      throw new IllegalArgumentException("Destination buffer must be writable");
    }

    // Calculate how much is available before narrowing the file offset to an array index.
    int available = offset < data.length ? data.length - (int) offset : 0;
    int bytesRead = Math.min(requested, available);
    if (bytesRead > 0) {
      destination.put(data, (int) offset, bytesRead);
    }
    if (bytesRead < requested) {
      throw new EOFException("Unexpected end of file at byte offset " + (offset + bytesRead));
    }
  }

  @Override
  public void writeFully(long offset, ByteBuffer source) throws IOException {
    int requested = source.remaining();
    checkTransfer(offset, requested);
    if (requested == 0) {
      return;
    }

    long end = offset + requested;
    if (end > MAX_FILE_BYTES) {
      throw new IOException("Write exceeds the simulated disk's size limit");
    }

    if (end > data.length) {
      // Preserve existing bytes. Java zero-fills the newly allocated region.
      data = Arrays.copyOf(data, (int) end);
    }
    source.get(data, (int) offset, requested);
  }

  @Override
  public long size() throws IOException {
    checkOpen();
    return data.length;
  }

  @Override
  public void truncate(long size) throws IOException {
    checkOpen();
    if (size < 0) {
      throw new IllegalArgumentException("File size cannot be negative");
    }
    if (size < data.length) {
      data = Arrays.copyOf(data, (int) size);
    }
  }

  @Override
  public void sync() throws IOException {
    checkOpen();
    // Phase 4 will use this call to make pending writes durable.
  }

  @Override
  public void close() {
    closed = true;
  }

  private void checkTransfer(long offset, int byteCount) throws ClosedChannelException {
    // Validate the range before adding the byte count to the offset.
    if (offset < 0 || offset > Long.MAX_VALUE - byteCount) {
      throw new IllegalArgumentException("Invalid file range at byte offset " + offset);
    }
    checkOpen();
  }

  private void checkOpen() throws ClosedChannelException {
    if (closed) {
      throw new ClosedChannelException();
    }
  }
}
