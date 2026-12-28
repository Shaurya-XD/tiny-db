package dev.tinydb.io;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

public interface FileIO extends Closeable {
  /** Reads the requested number of bytes into a buffer */
  void readFully(long offset, ByteBuffer destination) throws IOException;

  /** Writes the remaining buffer bytes into the file */
  void writeFully(long offset, ByteBuffer source) throws IOException;

  /** Returns the current file size in bytes. */
  long size() throws IOException;

  /** Shrinks the file to the given size if needed. A larger size leaves it unchanged. */
  void truncate(long size) throws IOException;

  /** Requests that file changes be flushed to underlying storage */
  void sync() throws IOException;

  /** Releases the underlying file resource. */
  @Override
  void close() throws IOException;
}
