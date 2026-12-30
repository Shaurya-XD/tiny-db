package dev.tinydb.crash;

import dev.tinydb.io.FileIO;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Test-only disk with separate volatile and durable images. */
public final class CrashDisk {

  private static final int MAX_FILE_BYTES = 64 * 1024 * 1024;

  public enum Persistence {
    DISCARD,
    PREFIX,
    SUBSET,
    TORN
  }

  /** Counts operations across both the database and its WAL. */
  public static final class Controller {
    private final List<CrashDisk> disks = new ArrayList<>();
    private final Random random;
    private final Persistence persistence;
    private int remaining;

    public Controller(long seed, Persistence persistence) {
      this.random = new Random(seed);
      this.persistence = persistence;
    }

    /** Arms a one-shot crash after the given one-based operation number. */
    public void arm(int operation) {
      if (operation <= 0) {
        throw new IllegalArgumentException("Crash operation must be positive");
      }
      remaining = operation;
    }

    private void afterOperation(String operation) {
      if (remaining == 0 || --remaining != 0) {
        return;
      }

      for (CrashDisk disk : disks) {
        disk.powerLoss(persistence, random);
      }
      throw new SimulatedCrashException("Power loss after " + operation);
    }
  }

  private final Controller controller;
  private final List<Change> pending = new ArrayList<>();
  private byte[] durable = new byte[0];
  private byte[] working = new byte[0];
  private long generation;

  public CrashDisk(Controller controller) {
    this.controller = controller;
    controller.disks.add(this);
  }

  /** Opens a fresh handle to this simulated backing file. */
  public FileIO open() {
    return new Handle(generation);
  }

  private void powerLoss(Persistence persistence, Random random) {
    switch (persistence) {
      case DISCARD -> {
        // The durable image already contains everything saved by the last sync.
      }
      case PREFIX -> persistPrefix(random.nextInt(pending.size() + 1));
      case SUBSET -> {
        // Preserve issue order among the operations that survive.
        for (Change change : pending) {
          if (random.nextBoolean()) {
            durable = change.apply(durable);
          }
        }
      }
      case TORN -> {
        int full = random.nextInt(pending.size() + 1);
        persistPrefix(full);
        if (full < pending.size() && pending.get(full) instanceof Write write) {
          int length = random.nextInt(write.bytes().length);
          if (length > 0) {
            durable =
                new Write(write.offset(), Arrays.copyOf(write.bytes(), length)).apply(durable);
          }
        }
      }
    }

    pending.clear();
    working = durable.clone();
    generation++;
  }

  private void persistPrefix(int count) {
    for (int i = 0; i < count; i++) {
      durable = pending.get(i).apply(durable);
    }
  }

  private interface Change {
    byte[] apply(byte[] image);
  }

  private record Write(int offset, byte[] bytes) implements Change {

    @Override
    public byte[] apply(byte[] image) {
      int end = offset + bytes.length;
      byte[] result = end > image.length ? Arrays.copyOf(image, end) : image;
      System.arraycopy(bytes, 0, result, offset, bytes.length);
      return result;
    }
  }

  private record Truncate(int size) implements Change {

    @Override
    public byte[] apply(byte[] image) {
      return size < image.length ? Arrays.copyOf(image, size) : image;
    }
  }

  private final class Handle implements FileIO {
    private final long openedGeneration;
    private boolean closed;

    private Handle(long openedGeneration) {
      this.openedGeneration = openedGeneration;
    }

    @Override
    public void readFully(long offset, ByteBuffer destination) throws IOException {
      checkOpen();
      int requested = destination.remaining();
      checkRange(offset, requested);
      if (requested == 0) {
        return;
      }
      if (destination.isReadOnly()) {
        throw new IllegalArgumentException("Destination buffer must be writable");
      }

      int available = offset < working.length ? working.length - (int) offset : 0;
      int count = Math.min(requested, available);
      if (count > 0) {
        destination.put(working, (int) offset, count);
      }
      if (count < requested) {
        throw new EOFException("Short simulated disk read at offset " + offset);
      }
    }

    @Override
    public void writeFully(long offset, ByteBuffer source) throws IOException {
      checkOpen();
      int length = source.remaining();
      checkRange(offset, length);
      if (length == 0) {
        return;
      }
      if (offset + length > MAX_FILE_BYTES) {
        throw new IOException("Simulated file exceeds its size limit");
      }

      // Capture the bytes now so later changes to the caller's buffer have no effect.
      byte[] bytes = new byte[length];
      source.get(bytes);
      Write write = new Write((int) offset, bytes);
      working = write.apply(working);
      pending.add(write);
      controller.afterOperation("write");
    }

    @Override
    public long size() throws IOException {
      checkOpen();
      return working.length;
    }

    @Override
    public void truncate(long size) throws IOException {
      checkOpen();
      if (size < 0) {
        throw new IllegalArgumentException("Negative file size");
      }
      if (size < working.length) {
        Truncate truncate = new Truncate((int) size);
        working = truncate.apply(working);
        pending.add(truncate);
      }
      controller.afterOperation("truncate");
    }

    @Override
    public void sync() throws IOException {
      checkOpen();
      durable = working.clone();
      pending.clear();

      // A crash here can leave durable bytes even though sync never returned.
      controller.afterOperation("sync");
    }

    @Override
    public void close() {
      closed = true;
    }

    private void checkOpen() throws ClosedChannelException {
      if (closed || openedGeneration != generation) {
        throw new ClosedChannelException();
      }
    }

    private static void checkRange(long offset, int length) {
      if (offset < 0 || offset > Long.MAX_VALUE - length) {
        throw new IllegalArgumentException("Invalid simulated disk range");
      }
    }
  }
}
