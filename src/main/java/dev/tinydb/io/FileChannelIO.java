package dev.tinydb.io;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import dev.tinydb.common.DatabaseBusyException;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

public final class FileChannelIO implements FileIO {

  // stores the channel connected to the file
  private final FileChannel channel;

  private FileChannelIO(FileChannel channel) {
    this.channel = channel;
  }

  // Opens an existing file for reading and writing, or creates it if it is missing.
  public static FileChannelIO open(Path path) throws IOException {
    var options = Set.of(READ, WRITE, CREATE);

    // This checks whether the filesystem supports POSIX file attributes.
    // POSIX is a standard used by Unix-like operating systems (Linux, macOS) for things like file
    // permissions.
    if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      // Apply owner-only permissions at creation time, without changing existing files.
      var permissions =
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
      return new FileChannelIO(FileChannel.open(path, options, permissions));
    }

    return new FileChannelIO(FileChannel.open(path, options));
  }

  /** Acquires an exclusive lock that stays held until this channel closes. */
  public void lockExclusive() throws IOException {
    try {
      if (channel.tryLock() == null) {
        throw new DatabaseBusyException("Database file is already locked");
      }
    } catch (OverlappingFileLockException e) {
      throw new DatabaseBusyException("Database file is already locked in this JVM");
    }
  }

  @Override
  public void readFully(long offset, ByteBuffer destination) throws IOException {
    checkTransfer(offset, destination.remaining());

    long position = offset;
    while (destination.hasRemaining()) {
      int bytesRead = channel.read(destination, position);
      if (bytesRead == -1) {
        throw new EOFException("Unexpected end of file at byte offset " + position);
      }
      if (bytesRead == 0) {
        throw new IOException("Read made no progress at byte offset " + position);
      }

      // FileChannel advances the buffer position. We advance the file offset.
      position += bytesRead;
    }
  }

  @Override
  public void writeFully(long offset, ByteBuffer source) throws IOException {
    checkTransfer(offset, source.remaining());

    long position = offset;
    while (source.hasRemaining()) {
      int bytesWritten = channel.write(source, position);
      if (bytesWritten == 0) {
        throw new IOException("Write made no progress at byte offset " + position);
      }

      position += bytesWritten;
    }
  }

  @Override
  public long size() throws IOException {
    return channel.size();
  }

  @Override
  public void truncate(long size) throws IOException {
    channel.truncate(size);
  }

  @Override
  public void sync() throws IOException {
    // Include metadata because writing can extend the file.
    channel.force(true);
  }

  @Override
  public void close() throws IOException {
    channel.close();
  }

  private void checkTransfer(long offset, int byteCount) throws ClosedChannelException {
    // Check before adding so an offset near Long.MAX_VALUE cannot wrap around.
    if (offset < 0 || offset > Long.MAX_VALUE - byteCount) {
      throw new IllegalArgumentException("Invalid file range at byte offset " + offset);
    }
    if (!channel.isOpen()) {
      throw new ClosedChannelException();
    }
  }
}
