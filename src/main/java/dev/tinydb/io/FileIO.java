package dev.tinydb.io;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Positional byte I/O for a database or write-ahead log file. */
public interface FileIO extends Closeable {

  /**
   * Fills the remaining region of a writable destination from the given byte offset. Advances the
   * buffer position by the bytes read, including on partial failure.
   *
   * @throws EOFException if the file ends before the destination is full
   * @throws IllegalArgumentException if the offset or byte range is invalid
   * @throws IOException if the file cannot be read
   */
  void readFully(long offset, ByteBuffer destination) throws IOException;

  /**
   * Writes the remaining bytes from the source starting at the given byte offset. Advances the
   * source position by the bytes written. A failure may leave a partial write.
   *
   * @throws IllegalArgumentException if the offset or byte range is invalid
   * @throws IOException if the file cannot be written
   */
  void writeFully(long offset, ByteBuffer source) throws IOException;

  /** Returns the current file size in bytes. */
  long size() throws IOException;

  /** Requests that file data and metadata be flushed to the underlying storage. */
  void sync() throws IOException;

  /** Releases the underlying file resource. */
  @Override
  void close() throws IOException;
}
